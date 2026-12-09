import Foundation
import AVFoundation
import AVKit
import CoreMedia
import UIKit
import SwiftUI
import os
import DialbirdCore
#if canImport(MediaPlayer)
import MediaPlayer
#endif
#if canImport(Libmpv)
import Libmpv
#elseif canImport(MPVKit)
import MPVKit
#endif

/// Persistent per-slot render host owning the `CAMetalLayer` (`MPVKit` `vo=gpu-next` + `gpu-api=vulkan`
/// + `gpu-context=moltenvk`) and `AVPlayerLayer`, so SwiftUI surface transitions (`LiveGuideView` <->
/// `PlayerOverlayView`, compact preview <-> inspector sheet) re-parent this view without ever reallocating
/// or invalidating the underlying `CAMetalLayer` pointer (`wid`) while the slot is active.
final class AppleSlotRenderView: UIView {
    override class var layerClass: AnyClass { CAMetalLayer.self }

    var metalLayer: CAMetalLayer {
        // Guaranteed by `layerClass`.
        // swiftlint:disable:next force_cast
        layer as! CAMetalLayer
    }

    let avPlayerLayer = AVPlayerLayer()

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .black
        isUserInteractionEnabled = false

        avPlayerLayer.backgroundColor = UIColor.black.cgColor
        avPlayerLayer.videoGravity = .resizeAspect
        avPlayerLayer.isHidden = true
        layer.addSublayer(avPlayerLayer)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func configureMetalLayerForHdr(enabled: Bool) {
        metalLayer.pixelFormat = enabled ? .rgba16Float : .bgra8Unorm
        #if !os(tvOS)
        metalLayer.wantsExtendedDynamicRangeContent = enabled
        #endif
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        let scale = window?.screen.scale ?? 1.0
        metalLayer.contentsScale = scale
        metalLayer.drawableSize = CGSize(
            width: max(1, bounds.width * scale),
            height: max(1, bounds.height * scale)
        )
        avPlayerLayer.frame = bounds
    }
}

/// Backing container view hosted inside SwiftUI slots (`VideoSlotSurface`) onto which `ApplePlaybackEngine`
/// re-parents the slot's persistent `AppleSlotRenderView` on iOS, iPadOS, and tvOS.
final class AppleVideoSurfaceView: UIView {
    weak var attachedEngine: ApplePlaybackEngine?
    var attachedSlotId: Int32 = -1

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .black
        clipsToBounds = true
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        for subview in subviews where subview is AppleSlotRenderView {
            if subview.frame != bounds {
                subview.frame = bounds
            }
        }
    }
}

extension Notification.Name {
    static let dialbirdFormatTelemetryDidChange = Notification.Name("DialbirdFormatTelemetryDidChange")
}

/// Live stream format & premium badge telemetry captured by `libmpv` or `AVPlayer` for HUD pills,
/// auto-fading stream-lock pop-up badges, and friendly Stats for Nerds labels.
struct AppleFormatBadgeTelemetry: Equatable {
    var width: Int32 = 0
    var height: Int32 = 0
    var fps: Float = 0
    var hdrFormat: String = "SDR"
    var dolbyVisionProfile: Int32 = 0
    var hdr10PlusPresent: Bool = false
    var audioMime: String = ""
    var audioCodec: String = ""
    var audioChannels: Int32 = 0
    var audioSampleRateHz: Int32 = 0
    var audioObjectFormat: String = ""
    var isImaxEnhanced: Bool = false
    var videoFriendlyLabel: String = "SDR"
    var audioFriendlyLabel: String = ""
    var badgePills: [String] = []
    var streamLockRevision: UInt64 = 0
}

/// Pure classifier mapping `libmpv` / `AVPlayer` stream metadata to `PremiumFormatFormatter` labels & pills.
enum AppleStreamFormatClassifier {
    private static let dvProfileRegex = try? NSRegularExpression(
        pattern: #"(?:dv(?:he|h1|av|a1)|dav1)\.(\d{2})|\bp(?:rofile)?[\s._-]*(\d{1,2})(?:\.\d+)?\b"#,
        options: [.caseInsensitive]
    )

    static func parseDolbyVisionProfile(_ hints: [String]) -> Int32 {
        for raw in hints {
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.isEmpty { continue }
            if let regex = dvProfileRegex,
               let match = regex.firstMatch(in: trimmed, range: NSRange(trimmed.startIndex..., in: trimmed)) {
                for idx in 1..<match.numberOfRanges {
                    if let range = Range(match.range(at: idx), in: trimmed),
                       let parsed = Int32(trimmed[range]),
                       parsed >= 1 && parsed <= 20 {
                        return parsed
                    }
                }
            }
            let lower = trimmed.lowercased()
            if (lower.contains("dolby") || lower.contains("dovi")) && (lower.contains("av1") || lower.contains("dav1")) {
                return 10
            }
        }
        return 0
    }

    static func classify(
        colormatrix: String = "",
        primaries: String = "",
        gamma: String = "",
        videoCodec: String = "",
        videoFormat: String = "",
        dynamicHdr10Plus: String = "",
        maxCllHint: String = "",
        audioCodec: String = "",
        audioCodecDesc: String = "",
        audioTrackTitle: String = "",
        audioChannels: Int32 = 0,
        audioSampleRateHz: Int32 = 0,
        mediaTitle: String = "",
        aspectRatio: Float = 0,
        width: Int32 = 0,
        height: Int32 = 0,
        fps: Float = 0,
        doviConversionMode: String = "",
        revision: UInt64 = 0
    ) -> AppleFormatBadgeTelemetry {
        let cm = colormatrix.lowercased()
        let pr = primaries.lowercased()
        let gm = gamma.lowercased()
        let vc = videoCodec.lowercased()
        let vf = videoFormat.lowercased()
        let dyn = "\(dynamicHdr10Plus) \(maxCllHint)".lowercased()

        let isDv = cm.contains("dolbyvision") || cm.contains("dovi") ||
            gm.contains("dolby") || vc.contains("dvhe") || vc.contains("dvh1") ||
            vc.contains("dvav") || vc.contains("dva1") || vc.contains("dav1") ||
            vc.contains("dolby") || vf.contains("dovi") || vf.contains("dolby")
        let dvProfile: Int32 = isDv ? max(0, parseDolbyVisionProfile([vc, vf, cm, gm])) : 0

        let hdr10Plus = !isDv && (
            dyn.contains("hdr10+") || dyn.contains("hdr10plus") || dyn.contains("2094") ||
            dynamicHdr10Plus.lowercased().contains("yes") || dynamicHdr10Plus.lowercased().contains("true") ||
            vc.contains("hdr10+") || vc.contains("hdr10plus")
        )

        let hdrFormat: String
        if isDv {
            hdrFormat = "Dolby Vision"
        } else if hdr10Plus {
            hdrFormat = "HDR10+"
        } else if gm.contains("pq") || gm.contains("st2084") || gm.contains("smpte2084") {
            hdrFormat = "HDR10"
        } else if gm.contains("hlg") || gm.contains("arib") {
            hdrFormat = "HLG"
        } else if pr.contains("bt.2020") || pr.contains("bt2020") {
            hdrFormat = "HDR"
        } else {
            hdrFormat = "SDR"
        }

        let audioCombined = "\(audioCodec) \(audioCodecDesc) \(audioTrackTitle)".lowercased()
        let audioObjectFormat: String
        if (audioCombined.contains("truehd") || audioCombined.contains("mlp")) &&
            (audioCombined.contains("atmos") || audioCombined.contains("joc")) {
            audioObjectFormat = "Dolby Atmos (TrueHD)"
        } else if (audioCombined.contains("eac3") || audioCombined.contains("ec+3") || audioCombined.contains("e-ac-3")) &&
            (audioCombined.contains("joc") || audioCombined.contains("atmos")) {
            audioObjectFormat = "Dolby Atmos (E-AC-3 JOC)"
        } else if audioCombined.contains("atmos") {
            audioObjectFormat = "Dolby Atmos"
        } else if audioCombined.contains("dtsx-p2") || audioCombined.contains("dtsx_p2") ||
            audioCombined.contains("dts-uhd") || (audioCombined.contains("dts") && audioCombined.contains("p2")) {
            audioObjectFormat = "DTS:X P2"
        } else if audioCombined.contains("dtsx") || audioCombined.contains("dts-x") || audioCombined.contains("dts:x") {
            audioObjectFormat = "DTS:X"
        } else if audioCombined.contains("iamf") || audioCombined.contains("eclipsa") {
            audioObjectFormat = "Eclipsa Audio (IAMF)"
        } else if audioCombined.contains("mha1") || audioCombined.contains("mhm1") || audioCombined.contains("mpeg-h") {
            audioObjectFormat = "MPEG-H 3D Audio"
        } else {
            audioObjectFormat = ""
        }

        let isImax = PremiumFormatFormatter.shared.detectImaxEnhanced(
            audioMime: audioCodecDesc,
            audioCodec: audioCodec,
            audioObjectFormat: audioObjectFormat,
            title: mediaTitle,
            editionTitle: audioTrackTitle,
            aspectRatio: aspectRatio,
            hasImaxMetadataFlag: mediaTitle.lowercased().contains("imax") || audioTrackTitle.lowercased().contains("imax")
        )

        let videoFriendly = PremiumFormatFormatter.shared.formatVideoHdrLabel(
            hdrFormat: hdrFormat,
            dolbyVisionProfile: dvProfile,
            doviConversionMode: doviConversionMode
        )
        let audioFriendly = PremiumFormatFormatter.shared.formatAudioLabel(
            audioMime: audioCodecDesc,
            audioCodec: audioCodec,
            audioChannels: audioChannels,
            passthroughActive: false,
            audioObjectFormat: audioObjectFormat
        )
        let pills = PremiumFormatFormatter.shared.buildPopupBadgePills(
            hdrFormat: hdrFormat,
            dolbyVisionProfile: dvProfile,
            audioMime: audioCodecDesc,
            audioCodec: audioCodec,
            audioObjectFormat: audioObjectFormat,
            isImaxEnhanced: isImax,
            width: width,
            height: height,
            doviConversionMode: doviConversionMode
        )

        return AppleFormatBadgeTelemetry(
            width: width,
            height: height,
            fps: fps,
            hdrFormat: hdrFormat,
            dolbyVisionProfile: dvProfile,
            hdr10PlusPresent: hdr10Plus,
            audioMime: audioCodecDesc,
            audioCodec: audioCodec,
            audioChannels: audioChannels,
            audioSampleRateHz: audioSampleRateHz,
            audioObjectFormat: audioObjectFormat,
            isImaxEnhanced: isImax,
            videoFriendlyLabel: videoFriendly,
            audioFriendlyLabel: audioFriendly,
            badgePills: pills,
            streamLockRevision: revision
        )
    }
}

/// Pure testable option builder for `MPVKit` (`mpvkit/MPVKit` LGPL) configuring `vo=gpu-next`
/// with `gpu-api=vulkan` / `gpu-context=moltenvk` into `CAMetalLayer`, `target-colorspace-hint=yes`
/// and `libplacebo` HDR10/HLG/Dolby Vision handling, `libass`, lossless on-device
/// 7.1 LPCM / E-AC-3 Atmos MAT decoding (avoiding PMS 1.43.5 7.1 DTS:X -> 5.1 FLAC transcode),
/// `.ts`/fMP4 & cache parity, `sub-use-margins`, and `*.plex.direct` `verifyhost` TLS checks.
struct AppleMpvOptionProfile: Equatable {
    enum WidLayerKind: Equatable {
        case metalLayer
    }

    let vo: String
    let widLayerKind: WidLayerKind
    let options: [String: String]
    let doviProfile7Mode: DoviProfile7Mode
    let pgsHdrBrightnessPercent: Int
    let preservesHdmiMultichannel: Bool
    let avoidsPlexDtsXFlacTrap: Bool
    let plexDirectVerifyHost: String?
}

enum AppleMpvOptionBuilder {
    static func isTsOrFmp4Stream(url: URL) -> Bool {
        let ext = url.pathExtension.lowercased()
        if ext == "ts" || ext == "m2ts" || ext == "mts" || ext == "m4s" {
            return true
        }
        let lower = url.absoluteString.lowercased()
        return lower.contains(".ts?") || lower.hasSuffix(".ts") ||
            lower.contains("fmp4") || lower.contains("mpegts") ||
            lower.contains("format=ts") || lower.contains("output=ts") ||
            lower.contains("output=mpegts") || lower.contains(".m4s")
    }

    static func build(
        url: URL,
        engineConfig: PlayerEngineConfig,
        isHdmiOutput: Bool,
        isMultiView: Bool,
        videoDecoderOverride: VideoDecoderMode? = nil,
        startPositionMs: Int64? = nil,
        playWhenReady: Bool = true,
        subUseMargins: Bool = false
    ) -> AppleMpvOptionProfile {
        let effectiveSoftware = (videoDecoderOverride ?? engineConfig.videoDecoderMode) == .software
        let doviMode = engineConfig.doviProfile7Mode
        let pgsBrightness = Int(engineConfig.clampedPgsHdrBrightnessPercent)
        let host = url.host?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let plexDirectHost = host.lowercased().hasSuffix(".plex.direct") ? host : nil

        let maxBytes = isMultiView
            ? min(Int(engineConfig.liveBufferProfile.targetBytes), 16 * 1024 * 1024)
            : Int(engineConfig.liveBufferProfile.targetBytes)
        let baseReadAhead = max(4, Int(engineConfig.liveBufferProfile.maxMs) / 1000)
        let timeshiftSec = max(0, Int(engineConfig.liveTimeshiftSec))
        let cacheSecs = timeshiftSec > 0 ? max(baseReadAhead, timeshiftSec) : baseReadAhead
        let backBytes = max(0, Int(engineConfig.liveBackBufferMs)) * 1024

        var opts: [String: String] = [
            "vo": "gpu-next",
            "gpu-api": "vulkan",
            "gpu-context": "moltenvk",
            "hwdec": effectiveSoftware ? "no" : "videotoolbox",
            "keep-open": "yes",
            "tls-verify": "yes",
            "volume-max": "200",
            "sub-ass": engineConfig.useLibassForAss ? "yes" : "no",
            "sub-ass-override": "no",
            "sub-use-margins": subUseMargins ? "yes" : "no",
            "ad-lavc-downmix": "no",
            "demuxer-mkv-probe-start-time": "no",
            "demuxer-lavf-analyzeduration": "1.2",
            "demuxer-lavf-probesize": "1048576",
            "network-timeout": "15",
            "cache": "yes",
            "demuxer-max-bytes": "\(maxBytes)",
            "demuxer-readahead-secs": "\(baseReadAhead)",
            "cache-secs": "\(cacheSecs)",
            "audio-channels": isHdmiOutput ? "7.1,5.1,stereo" : "auto-safe",
            // Decode DTS:X / DTS-HD / TrueHD on-device via FFmpeg -> 7.1 LPCM on Apple (never trigger PMS 7.1 DTS:X -> 5.1 FLAC).
            "audio-spdif": "",
            "target-colorspace-hint": "yes",
            "load-unsafe-playlists": "no",
            "input-default-bindings": "no",
        ]

        if backBytes > 0 || timeshiftSec > 0 {
            let clampedBack = min(64 * 1024 * 1024, max(backBytes, 16 * 1024 * 1024))
            opts["demuxer-max-back-bytes"] = "\(clampedBack)"
        }

        if doviMode == .forceHdr10 {
            opts["hdr-compute-peak"] = "yes"
            opts["tone-mapping"] = "auto"
        } else {
            opts["hdr-compute-peak"] = "no"
        }

        if pgsBrightness < 100 {
            let alpha = Double(pgsBrightness) / 100.0
            opts["sub-color"] = String(format: "%.2f/%.2f/%.2f/1.00", alpha, alpha, alpha)
        }

        if let plexDirectHost {
            opts["stream-lavf-o"] = "verifyhost=\(plexDirectHost)"
        }

        if let startMs = startPositionMs, startMs > 0 {
            opts["start"] = String(format: "%.3f", Double(startMs) / 1000.0)
        }
        if !playWhenReady {
            opts["pause"] = "yes"
        }

        return AppleMpvOptionProfile(
            vo: opts["vo"] ?? "gpu-next",
            widLayerKind: .metalLayer,
            options: opts,
            doviProfile7Mode: doviMode,
            pgsHdrBrightnessPercent: pgsBrightness,
            preservesHdmiMultichannel: isHdmiOutput,
            avoidsPlexDtsXFlacTrap: opts["ad-lavc-downmix"] == "no" && opts["audio-spdif"] == "",
            plexDirectVerifyHost: plexDirectHost
        )
    }

    static func isHdmiRouteActive() -> Bool {
        let outputs = AVAudioSession.sharedInstance().currentRoute.outputs
        return outputs.contains { $0.portType == .HDMI }
    }

    static func audioPathSummary(channels: Int32, isHdmi: Bool, codec: String) -> String {
        let chLabel = channels >= 8 ? "7.1" : (channels >= 6 ? "5.1" : "\(max(2, channels))ch")
        let lowerCodec = codec.lowercased()
        if lowerCodec.contains("eac3") && lowerCodec.contains("joc") {
            return "E-AC-3 Atmos MAT (\(chLabel))"
        }
        return isHdmi ? "AVFoundation LPCM \(chLabel) (HDMI)" : "AVFoundation LPCM \(chLabel)"
    }
}

/// Pure testable planner for Plex SMB (`plexsmb://` / `smb://`) -> HTTP fallback transitions and
/// sanitized outbound HTTP headers.
enum ApplePlexSmbPlaybackPlanner {
    static let fallbackUrlHeaderName = "X-Dialbird-Smb-Fallback-Url"

    struct PrePlaybackPlan: Equatable {
        let effectiveUrl: String
        let activeFallbackUrl: String?
        let fallbackAttempted: Bool
    }

    static func isSmbUrl(_ raw: String) -> Bool {
        let lower = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return lower.hasPrefix("plexsmb://") || lower.hasPrefix("smb://")
    }

    static func extractOutboundHeadersAndFallback(
        from headers: [String: String]
    ) -> (outbound: [String: String], headerFallbackUrl: String?) {
        var outbound: [String: String] = [:]
        var headerFallback: String? = nil
        for (k, v) in headers {
            if k.caseInsensitiveCompare(fallbackUrlHeaderName) == .orderedSame {
                let trimmed = v.trimmingCharacters(in: .whitespacesAndNewlines)
                if !trimmed.isEmpty {
                    headerFallback = trimmed
                }
            } else {
                outbound[k] = v
            }
        }
        return (outbound, headerFallback)
    }

    static func resolvePrePlaybackPlan(
        loopbackUrl: String?,
        fallbackUrl: String?
    ) -> PrePlaybackPlan {
        let cleanLoopback = loopbackUrl?.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanFallback = fallbackUrl?.trimmingCharacters(in: .whitespacesAndNewlines)
        if let cleanLoopback, !cleanLoopback.isEmpty {
            return PrePlaybackPlan(
                effectiveUrl: cleanLoopback,
                activeFallbackUrl: (cleanFallback?.isEmpty == false) ? cleanFallback : nil,
                fallbackAttempted: false
            )
        }
        if let cleanFallback, !cleanFallback.isEmpty {
            return PrePlaybackPlan(
                effectiveUrl: cleanFallback,
                activeFallbackUrl: nil,
                fallbackAttempted: true
            )
        }
        return PrePlaybackPlan(effectiveUrl: "", activeFallbackUrl: nil, fallbackAttempted: true)
    }

    static func copyConfig(
        _ config: SlotPlaybackConfig,
        resumePositionMs: Int64?
    ) -> SlotPlaybackConfig {
        guard !config.isLive, let resumeMs = resumePositionMs, resumeMs > 0 else {
            return config
        }
        return SlotPlaybackConfig(
            channelId: config.channelId,
            isLive: config.isLive,
            isMultiView: config.isMultiView,
            forcedFormat: config.forcedFormat,
            playWhenReady: config.playWhenReady,
            startPositionMs: KotlinLong(value: resumeMs),
            isVodReplay: config.isVodReplay,
            bypassVodDiskCache: config.bypassVodDiskCache,
            preserveTrackOverrides: config.preserveTrackOverrides,
            preferExtensionAudio: config.preferExtensionAudio,
            enableMediaSession: config.enableMediaSession,
            engineConfig: config.engineConfig,
            aspectMode: config.aspectMode,
            videoDecoderOverride: config.videoDecoderOverride,
            loudnessMode: config.loudnessMode,
            backupDnsAttempted: config.backupDnsAttempted,
            externalSubtitles: config.externalSubtitles
        )
    }
}

/// SwiftUI view binding a concrete `ApplePlaybackEngine` slot ID (`0` = Primary / Guide preview, `0...3` = Multi-View).
struct VideoSlotSurface: UIViewRepresentable {
    let slotId: Int
    let engine: ApplePlaybackEngine
    let aspectMode: VideoAspectMode

    func makeUIView(context: Context) -> AppleVideoSurfaceView {
        let view = AppleVideoSurfaceView()
        engine.attachSurface(view, forSlotId: Int32(slotId), aspectMode: aspectMode)
        return view
    }

    func updateUIView(_ uiView: AppleVideoSurfaceView, context: Context) {
        if let prevEngine = uiView.attachedEngine,
           (prevEngine !== engine || uiView.attachedSlotId != Int32(slotId)),
           uiView.attachedSlotId >= 0 {
            prevEngine.detachSurface(uiView, forSlotId: uiView.attachedSlotId)
        }
        engine.attachSurface(uiView, forSlotId: Int32(slotId), aspectMode: aspectMode)
    }

    static func dismantleUIView(_ uiView: AppleVideoSurfaceView, coordinator: ()) {
        uiView.attachedEngine?.detachSurface(uiView, forSlotId: uiView.attachedSlotId)
        uiView.attachedEngine = nil
        uiView.attachedSlotId = -1
    }
}

/// Hybrid Apple playback engine combining:
/// - `MPVKit` (`libmpv` + Metal/MoltenVK `gpu-next` + `videotoolbox` / software fallback) for MPEG-TS, MKV, AC3/EAC3/DTS, custom headers, and Multi-View tiles
/// - `AVPlayer` (`AVURLAsset` + `AVPictureInPictureController` + AirPlay 2) for clean HLS `.m3u8` / progressive MP4 playback on iOS/iPadOS/tvOS
final class ApplePlaybackEngine: ApplePlaybackEngineBase {
    private let handlesLock = NSLock()
    private var handles: [Int32: ApplePlayerSlotHandle] = [:]
    private var surfaceRefs: [Int32: AppleVideoSurfaceView] = [:]
    private var slotRenderViews: [Int32: AppleSlotRenderView] = [:]
    private var surfaceLock = NSLock()
    private var focusedAudioSlotId: Int32 = 0
    fileprivate private(set) var backgroundAudioOnly: Bool = false
    private(set) var captionOffsetMs: Int64 = 0
    private var perTitleSubtitleOffsetsMs: [String: Int64] = [:]
    private(set) var subUseMargins: Bool = false
    private var audioSyncOffsetMs: Int32 = 0
    private var loudnessMode: BroadcastLoudnessMode = .off
    private let telemetryLock = NSLock()
    private var formatTelemetryBySlot: [Int32: AppleFormatBadgeTelemetry] = [:]
    private var streamLockRevisionCounter: UInt64 = 0

    var plexConfigProvider: (() -> PlexConfig?)?
    var plexActiveTargetFallbackProvider: (() -> String?)?
    var plexActiveBaseUrlProvider: (() -> String)?

    override init() {
        super.init()
    }

    deinit {
        teardownAllHandles(syncMain: false)
    }

    override func releaseAll() {
        super.releaseAll()
        teardownAllHandles(syncMain: true)
    }

    private func teardownAllHandles(syncMain: Bool) {
        handlesLock.lock()
        let remaining = Array(handles.values)
        handles.removeAll()
        handlesLock.unlock()

        for handle in remaining {
            handle.teardown(syncMain: syncMain)
            removeSlotState(slotId: handle.slotId)
        }

        telemetryLock.lock()
        formatTelemetryBySlot.removeAll()
        telemetryLock.unlock()

        surfaceLock.lock()
        surfaceRefs.removeAll()
        let renderViewsToRemove = Array(slotRenderViews.values)
        slotRenderViews.removeAll()
        surfaceLock.unlock()

        if !renderViewsToRemove.isEmpty {
            let cleanup: () -> Void = {
                for renderView in renderViewsToRemove {
                    renderView.avPlayerLayer.player = nil
                    renderView.avPlayerLayer.isHidden = true
                    renderView.removeFromSuperview()
                }
            }
            if Thread.isMainThread {
                cleanup()
            } else {
                DispatchQueue.main.async(execute: cleanup)
            }
        }
    }

    override func acquireSlot(slotId: Int32) -> PlayerSlotHandle {
        handlesLock.lock()
        if let existing = handles[slotId] {
            handlesLock.unlock()
            return existing
        }
        let created = ApplePlayerSlotHandle(slotId: slotId, engine: self)
        handles[slotId] = created
        handlesLock.unlock()
        return created
    }

    override func releaseSlot(slotId: Int32) {
        handlesLock.lock()
        let existing = handles.removeValue(forKey: slotId)
        handlesLock.unlock()
        existing?.teardown(syncMain: true)

        surfaceLock.lock()
        surfaceRefs.removeValue(forKey: slotId)
        let renderViewToRemove = slotRenderViews.removeValue(forKey: slotId)
        surfaceLock.unlock()

        if let renderViewToRemove {
            let cleanup: () -> Void = {
                renderViewToRemove.avPlayerLayer.player = nil
                renderViewToRemove.avPlayerLayer.isHidden = true
                renderViewToRemove.removeFromSuperview()
            }
            if Thread.isMainThread {
                cleanup()
            } else {
                DispatchQueue.main.async(execute: cleanup)
            }
        }

        telemetryLock.lock()
        formatTelemetryBySlot.removeValue(forKey: slotId)
        telemetryLock.unlock()
        removeSlotState(slotId: slotId)
        notifyPoolChanged()
        notifyPlaybackActivityChanged()
    }

    override func supportsSoftwareVideoDecoder() -> Bool {
        #if canImport(Libmpv) || canImport(MPVKit)
        return true
        #else
        return false
        #endif
    }

    override func supportsSoftwareVideoOrAudioDecoding() -> Bool {
        #if canImport(Libmpv) || canImport(MPVKit)
        return true
        #else
        return false
        #endif
    }

    override func supportsJellyfinFfmpegAudio() -> Bool {
        #if canImport(Libmpv) || canImport(MPVKit)
        return true
        #else
        return false
        #endif
    }

    override func recommendedMaxMultiViewSlots() -> Int32 {
        #if os(tvOS)
        return 4
        #else
        return UIDevice.current.userInterfaceIdiom == .pad ? 4 : 2
        #endif
    }

    override func setBackgroundAudioOnly(enabled: Bool) {
        backgroundAudioOnly = enabled
        handlesLock.lock()
        let copy = Array(handles.values)
        handlesLock.unlock()
        copy.forEach { $0.setBackgroundAudioOnly(enabled) }
    }

    override func setFocusedAudioSlot(slotId: Int32) {
        focusedAudioSlotId = slotId
        handlesLock.lock()
        let copy = Array(handles.values)
        handlesLock.unlock()
        for handle in copy {
            handle.setVolume(volume: handle.slotId == slotId ? 1.0 : 0.0)
        }
    }

    override func updateCaptionOffsetMs(offsetMs: Int64) {
        let clamped = max(-10_000, min(10_000, offsetMs))
        captionOffsetMs = clamped
        handlesLock.lock()
        let copy = Array(handles.values)
        handlesLock.unlock()
        copy.forEach { $0.setSubtitleDelayMs(clamped) }
    }

    func setPerTitleSubtitleOffsetMs(_ offsetMs: Int64, titleScope: String?) {
        let clamped = max(-10_000, min(10_000, offsetMs))
        if let scope = titleScope?.trimmingCharacters(in: .whitespacesAndNewlines), !scope.isEmpty {
            telemetryLock.lock()
            if clamped == 0 {
                perTitleSubtitleOffsetsMs.removeValue(forKey: scope)
            } else {
                perTitleSubtitleOffsetsMs[scope] = clamped
            }
            telemetryLock.unlock()
        }
        updateCaptionOffsetMs(offsetMs: clamped)
    }

    func effectiveSubtitleOffsetMs(forTitleScope scope: String?) -> Int64 {
        if let scope = scope?.trimmingCharacters(in: .whitespacesAndNewlines), !scope.isEmpty {
            telemetryLock.lock()
            let cached = perTitleSubtitleOffsetsMs[scope]
            telemetryLock.unlock()
            if let cached { return cached }
        }
        return captionOffsetMs
    }

    func setSubUseMargins(_ enabled: Bool) {
        subUseMargins = enabled
        handlesLock.lock()
        let copy = Array(handles.values)
        handlesLock.unlock()
        copy.forEach { $0.applySubUseMargins(enabled) }
    }

    func formatTelemetry(forSlotId slotId: Int32 = 0) -> AppleFormatBadgeTelemetry {
        telemetryLock.lock()
        defer { telemetryLock.unlock() }
        return formatTelemetryBySlot[slotId] ?? AppleFormatBadgeTelemetry()
    }

    fileprivate func updateFormatTelemetry(slotId: Int32, _ telemetry: AppleFormatBadgeTelemetry, bumpRevision: Bool) {
        telemetryLock.lock()
        var next = telemetry
        if bumpRevision {
            streamLockRevisionCounter &+= 1
            next.streamLockRevision = streamLockRevisionCounter
        } else {
            next.streamLockRevision = formatTelemetryBySlot[slotId]?.streamLockRevision ?? 0
        }
        let changed = formatTelemetryBySlot[slotId] != next
        formatTelemetryBySlot[slotId] = next
        telemetryLock.unlock()
        if changed {
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                NotificationCenter.default.post(
                    name: .dialbirdFormatTelemetryDidChange,
                    object: self,
                    userInfo: ["slotId": slotId]
                )
            }
        }
    }

    fileprivate func clearFormatTelemetry(slotId: Int32) {
        telemetryLock.lock()
        formatTelemetryBySlot.removeValue(forKey: slotId)
        telemetryLock.unlock()
    }

    override func updateAudioSyncOffsetMs(offsetMs: Int32) {
        audioSyncOffsetMs = offsetMs
        handlesLock.lock()
        let copy = Array(handles.values)
        handlesLock.unlock()
        copy.forEach { $0.setAudioDelayMs(delayMs: Int64(offsetMs)) }
    }

    override func updateBroadcastLoudnessMode(mode: BroadcastLoudnessMode) {
        loudnessMode = mode
        handlesLock.lock()
        let copy = Array(handles.values)
        handlesLock.unlock()
        copy.forEach { $0.setLoudnessMode(mode: mode) }
    }

    override func applyLiveSettings(slotId: Int32, config: PlayerEngineConfig, aspectMode: VideoAspectMode) {
        handlesLock.lock()
        let handle = handles[slotId]
        handlesLock.unlock()
        handle?.applyAspectMode(aspectMode)
        handle?.setAudioDelayMs(delayMs: Int64(config.audioSyncOffsetMs))
        handle?.setLoudnessMode(mode: config.broadcastLoudnessMode)
        handle?.setVideoDecoderOverride(mode: config.videoDecoderMode)
        handle?.setAudioGainPercent(percent: config.clampedAudioGainPercent)
        handle?.applyPlexAvSettings(config: config)
    }

    func canStartPictureInPicture(slotId: Int32 = 0) -> Bool {
        #if !os(tvOS)
        handlesLock.lock()
        let handle = handles[slotId]
        handlesLock.unlock()
        return handle?.canStartPictureInPicture() ?? false
        #else
        return false
        #endif
    }

    func togglePictureInPicture(slotId: Int32 = 0) {
        #if !os(tvOS)
        handlesLock.lock()
        let handle = handles[slotId]
        handlesLock.unlock()
        handle?.togglePictureInPicture()
        #endif
    }

    fileprivate func slotRenderViewOnMain(forSlotId slotId: Int32) -> AppleSlotRenderView {
        dispatchPrecondition(condition: .onQueue(.main))
        surfaceLock.lock()
        if let existing = slotRenderViews[slotId] {
            surfaceLock.unlock()
            return existing
        }
        surfaceLock.unlock()

        let created = AppleSlotRenderView(frame: .zero)
        created.autoresizingMask = [.flexibleWidth, .flexibleHeight]

        surfaceLock.lock()
        if let raced = slotRenderViews[slotId] {
            surfaceLock.unlock()
            return raced
        }
        slotRenderViews[slotId] = created
        surfaceLock.unlock()
        return created
    }

    func attachSurface(_ view: AppleVideoSurfaceView, forSlotId slotId: Int32, aspectMode: VideoAspectMode) {
        let apply: () -> Void = { [weak self] in
            guard let self else { return }
            view.attachedEngine = self
            view.attachedSlotId = slotId

            let renderView = self.slotRenderViewOnMain(forSlotId: slotId)
            if renderView.superview !== view {
                renderView.removeFromSuperview()
                renderView.frame = view.bounds
                renderView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
                view.addSubview(renderView)
            } else if renderView.frame != view.bounds {
                renderView.frame = view.bounds
            }
            renderView.setNeedsLayout()

            self.surfaceLock.lock()
            self.surfaceRefs[slotId] = view
            self.surfaceLock.unlock()

            self.handlesLock.lock()
            let handle = self.handles[slotId]
            self.handlesLock.unlock()
            handle?.bindRenderView(renderView, aspectMode: aspectMode)
        }
        if Thread.isMainThread {
            apply()
        } else {
            DispatchQueue.main.async(execute: apply)
        }
    }

    func detachSurface(_ view: AppleVideoSurfaceView, forSlotId slotId: Int32) {
        guard slotId >= 0 else { return }
        let apply: () -> Void = { [weak self] in
            guard let self else { return }
            self.surfaceLock.lock()
            if self.surfaceRefs[slotId] === view {
                self.surfaceRefs.removeValue(forKey: slotId)
            }
            let renderView = self.slotRenderViews[slotId]
            self.surfaceLock.unlock()

            if let renderView, renderView.superview === view {
                renderView.removeFromSuperview()
            }
        }
        if Thread.isMainThread {
            apply()
        } else {
            DispatchQueue.main.async(execute: apply)
        }
    }
}

/// Concrete [ApplePlayerSlotHandleBase] driving AVPlayer or Libmpv for a single playback slot.
final class ApplePlayerSlotHandle: ApplePlayerSlotHandleBase {
    private enum Backend {
        case none
        case avPlayer
        case mpv
    }

    private weak var engine: ApplePlaybackEngine?
    private let stateLock = NSLock()

    private var backend: Backend = .none
    private var currentConfig: SlotPlaybackConfig?
    private var currentUrl: String = ""
    private var currentHeaders: [String: String] = [:]
    private var currentVolume: Float = 1.0
    private var currentAudioGainPercent: Int32 = PlaybackConstants.shared.MIN_AUDIO_GAIN_PERCENT
    private var currentSpeed: Float = 1.0
    private var currentAudioDelayMs: Int64 = 0
    private var currentSubtitleDelayMs: Int64 = 0
    private var currentAspectMode: VideoAspectMode = .fit
    private var currentDecoderOverride: VideoDecoderMode?
    private var currentLoudnessMode: BroadcastLoudnessMode = .off
    private var activeSmbFallbackUrl: String?
    private var activeSmbLoopbackUrl: String?
    private var smbFallbackAttempted: Bool = false
    private var openGeneration: UInt64 = 0
    private var activeProxyRouteId: String?
    private weak var boundRenderView: AppleSlotRenderView?

    // AVPlayer backend state
    private var avPlayer: AVPlayer?
    private var statusObserver: NSKeyValueObservation?
    private var rateObserver: NSKeyValueObservation?
    private var endObserver: NSObjectProtocol?
    private var errorObserver: NSObjectProtocol?
    #if !os(tvOS)
    private var pipController: AVPictureInPictureController?
    #endif

    // MediaSession / NowPlaying state
    private var remoteCommandsWanted = false
    private var playCommandTarget: Any?
    private var pauseCommandTarget: Any?
    private var togglePlayPauseCommandTarget: Any?

    // Libmpv backend state
    private let mpvLifecycle = AppleMpvLifecycleCoordinator()
    #if canImport(Libmpv) || canImport(MPVKit)
    private let mpvStateLock = NSLock()
    private var mpvPaused = false
    private var mpvBuffering = false
    private var lastObservedHttpStatus: Int32?
    private var lastObservedRetryAfter: String?
    #endif

    init(slotId: Int32, engine: ApplePlaybackEngine) {
        self.engine = engine
        super.init(slotId: slotId)
    }

    deinit {
        teardown(syncMain: false)
    }

    override func openResolvedStream(resolved: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
        let rawHeaders = buildRequestHeaders(resolved: resolved)
        let (headers, headerFallback) = ApplePlexSmbPlaybackPlanner.extractOutboundHeadersAndFallback(from: rawHeaders)
        let providerFallback = engine?.plexActiveTargetFallbackProvider?()?.trimmingCharacters(in: .whitespacesAndNewlines)
        let fallbackCandidate = (providerFallback?.isEmpty == false) ? providerFallback : headerFallback

        stateLock.lock()
        openGeneration &+= 1
        let gen = openGeneration
        let oldLoopback = activeSmbLoopbackUrl
        activeSmbLoopbackUrl = nil
        currentConfig = config
        currentUrl = resolved.url
        currentHeaders = headers
        activeSmbFallbackUrl = ApplePlexSmbPlaybackPlanner.isSmbUrl(resolved.url) ? fallbackCandidate : nil
        smbFallbackAttempted = false
        currentVolume = config.isMultiView ? 0.0 : 1.0
        currentAudioGainPercent = config.engineConfig.clampedAudioGainPercent
        currentAspectMode = config.aspectMode
        currentDecoderOverride = config.videoDecoderOverride
        currentLoudnessMode = config.loudnessMode
        stateLock.unlock()

        AppleSmbClient.shared.revokeStreamingLoopbackUrl(oldLoopback)

        engine?.initOrUpdateSlotOpening(slotId: slotId, config: config, streamUrl: resolved.url)
        engine?.notifyPoolChanged()
        engine?.notifyPlaybackActivityChanged()

        if ApplePlexSmbPlaybackPlanner.isSmbUrl(resolved.url) {
            let plexCfg = engine?.plexConfigProvider?()
            let activeBase = engine?.plexActiveBaseUrlProvider?() ?? ""
            Task.detached(priority: .userInitiated) { [weak self] in
                guard let self else { return }
                let loopback: String?
                if let plexCfg {
                    loopback = await AppleSmbClient.shared.plexStreamingLoopbackUrlAsync(
                        plexSmbUri: resolved.url,
                        plexConfig: plexCfg,
                        activeBaseUrl: activeBase
                    )
                } else {
                    loopback = nil
                }
                let plan = ApplePlexSmbPlaybackPlanner.resolvePrePlaybackPlan(
                    loopbackUrl: loopback,
                    fallbackUrl: fallbackCandidate
                )

                self.stateLock.lock()
                guard self.openGeneration == gen else {
                    self.stateLock.unlock()
                    AppleSmbClient.shared.revokeStreamingLoopbackUrl(loopback)
                    return
                }
                self.currentUrl = plan.effectiveUrl
                self.activeSmbFallbackUrl = plan.activeFallbackUrl
                self.smbFallbackAttempted = plan.fallbackAttempted
                self.activeSmbLoopbackUrl = (plan.effectiveUrl == loopback) ? loopback : nil
                self.stateLock.unlock()

                self.startPreparedStream(urlString: plan.effectiveUrl, headers: headers, config: config)
            }
            return
        }

        startPreparedStream(urlString: resolved.url, headers: headers, config: config)
    }

    private func startPreparedStream(
        urlString: String,
        headers: [String: String],
        config: SlotPlaybackConfig
    ) {
        guard !urlString.isEmpty,
              AppleStreamSecurity.isAllowedPlaybackURLString(urlString),
              let url = URL(string: urlString) else {
            let blockedByScheme = !urlString.isEmpty && URL(string: urlString) != nil
            engine?.emitSlotError(
                slotId: slotId,
                errorCode: blockedByScheme ? .transportBlocked : .unavailable,
                localizedMessage: blockedByScheme ? "Blocked unsupported stream URL scheme" : "Empty or invalid stream URL",
                httpStatusCode: nil,
                transportErrorMessage: blockedByScheme ? "Blocked unsupported stream URL scheme" : "Invalid stream URL",
                isBehindLiveWindow: false,
                isUnrecognizedFormat: true,
                isAudioDecoderError: false,
                isDecoderFailure: false,
                isCodecResourceExhausted: false,
                retryAfterHeader: nil
            )
            return
        }

        configureAudioSessionIfNeeded(isPrimarySlot: !config.isMultiView)
        if config.enableMediaSession && !config.isMultiView {
            installRemoteCommandsIfNeeded()
        }

        let preferMpv = shouldUseMpvBackend(url: url, config: config)
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            let renderView = self.boundRenderView ?? self.engine?.slotRenderViewOnMain(forSlotId: self.slotId)
            if preferMpv {
                self.startMpv(url: url, headers: headers, config: config, renderView: renderView)
            } else {
                self.startAvPlayer(url: url, headers: headers, config: config, renderView: renderView)
            }
        }
    }

    private func attemptSmbHttpFallbackIfEligible(resumePositionMs: Int64?) -> Bool {
        stateLock.lock()
        guard !smbFallbackAttempted,
              let smbFallbackStr = activeSmbFallbackUrl,
              !smbFallbackStr.isEmpty,
              let cfgSnapshot = currentConfig else {
            stateLock.unlock()
            return false
        }
        smbFallbackAttempted = true
        activeSmbFallbackUrl = nil
        let loopbackToRevoke = activeSmbLoopbackUrl
        activeSmbLoopbackUrl = nil
        let hdrSnapshot = currentHeaders
        let effectiveResumeMs = (resumePositionMs ?? 0) > 0
            ? resumePositionMs
            : cfgSnapshot.startPositionMs?.int64Value
        let effectiveConfig = ApplePlexSmbPlaybackPlanner.copyConfig(cfgSnapshot, resumePositionMs: effectiveResumeMs)
        currentConfig = effectiveConfig
        currentUrl = smbFallbackStr
        stateLock.unlock()

        AppleSmbClient.shared.revokeStreamingLoopbackUrl(loopbackToRevoke)

        guard AppleStreamSecurity.isAllowedPlaybackURLString(smbFallbackStr),
              let fallbackUrl = URL(string: smbFallbackStr) else {
            return false
        }

        let preferMpv = shouldUseMpvBackend(url: fallbackUrl, config: effectiveConfig)
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            let renderView = self.boundRenderView ?? self.engine?.slotRenderViewOnMain(forSlotId: self.slotId)
            if preferMpv {
                self.startMpv(url: fallbackUrl, headers: hdrSnapshot, config: effectiveConfig, renderView: renderView)
            } else {
                self.startAvPlayer(url: fallbackUrl, headers: hdrSnapshot, config: effectiveConfig, renderView: renderView)
            }
        }
        return true
    }

    func bindRenderView(_ renderView: AppleSlotRenderView, aspectMode: VideoAspectMode) {
        let hadRenderView = (boundRenderView === renderView)
        boundRenderView = renderView
        currentAspectMode = aspectMode
        switch backend {
        case .avPlayer:
            let bgOnly = (engine?.backgroundAudioOnly == true)
            renderView.avPlayerLayer.isHidden = bgOnly
            renderView.avPlayerLayer.player = bgOnly ? nil : avPlayer
            renderView.avPlayerLayer.videoGravity = Self.videoGravity(for: aspectMode)
            setupPipIfSupported(layer: renderView.avPlayerLayer)
        case .mpv:
            renderView.avPlayerLayer.isHidden = true
            renderView.avPlayerLayer.player = nil
            renderView.configureMetalLayerForHdr(enabled: currentConfig?.isMultiView != true)
            #if canImport(Libmpv) || canImport(MPVKit)
            let needsRestart = mpvLifecycle.withActiveHandle { mpv -> Bool in
                if !hadRenderView {
                    let layerAddress = Int(bitPattern: Unmanaged.passUnretained(renderView.metalLayer).toOpaque())
                    var wid = Int64(layerAddress)
                    let err = mpv_set_property(mpv, "wid", MPV_FORMAT_INT64, &wid)
                    if err < 0 {
                        return true
                    }
                }
                applyMpvAspect(mpv, aspectMode: aspectMode)
                return false
            } ?? false
            if needsRestart, let url = URL(string: currentUrl), let cfg = currentConfig {
                startMpv(url: url, headers: currentHeaders, config: cfg, renderView: renderView)
                return
            }
            #endif
        case .none:
            break
        }
    }

    func applyAspectMode(_ mode: VideoAspectMode) {
        currentAspectMode = mode
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            let gravity = Self.videoGravity(for: mode)
            self.boundRenderView?.avPlayerLayer.videoGravity = gravity
            #if canImport(Libmpv) || canImport(MPVKit)
            self.mpvLifecycle.withActiveHandle { mpv in
                self.applyMpvAspect(mpv, aspectMode: mode)
            }
            #endif
        }
    }

    func applyPlexAvSettings(config: PlayerEngineConfig) {
        stateLock.lock()
        if let cur = currentConfig {
            currentConfig = SlotPlaybackConfig(
                channelId: cur.channelId,
                isLive: cur.isLive,
                isMultiView: cur.isMultiView,
                forcedFormat: cur.forcedFormat,
                playWhenReady: cur.playWhenReady,
                startPositionMs: cur.startPositionMs,
                isVodReplay: cur.isVodReplay,
                bypassVodDiskCache: cur.bypassVodDiskCache,
                preserveTrackOverrides: cur.preserveTrackOverrides,
                preferExtensionAudio: cur.preferExtensionAudio,
                enableMediaSession: cur.enableMediaSession,
                engineConfig: config,
                aspectMode: cur.aspectMode,
                videoDecoderOverride: cur.videoDecoderOverride,
                loudnessMode: cur.loudnessMode,
                backupDnsAttempted: cur.backupDnsAttempted,
                externalSubtitles: cur.externalSubtitles
            )
        }
        let isMpvBackend = (backend == .mpv)
        stateLock.unlock()
        #if canImport(Libmpv) || canImport(MPVKit)
        if isMpvBackend {
            mpvLifecycle.withActiveHandle { mpv in
                setMpvOption(mpv, "sub-ass", config.useLibassForAss ? "yes" : "no")
                let alpha = Double(config.clampedPgsHdrBrightnessPercent) / 100.0
                let subColor = String(format: "%.2f/%.2f/%.2f/1.00", alpha, alpha, alpha)
                let propRc = mpv_set_property_string(mpv, "sub-color", subColor)
                if propRc < 0 {
                    let errMsg = String(cString: mpv_error_string(propRc))
                    Self.mpvLogger.error("mpv_set_property_string(sub-color) failed (\(propRc)): \(errMsg, privacy: .public)")
                }
            }
        }
        #endif
    }

    func setBackgroundAudioOnly(_ enabled: Bool) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            if enabled {
                self.boundRenderView?.avPlayerLayer.player = nil
                self.boundRenderView?.avPlayerLayer.isHidden = true
            } else if self.backend == .avPlayer {
                self.boundRenderView?.avPlayerLayer.isHidden = false
                self.boundRenderView?.avPlayerLayer.player = self.avPlayer
            }
        }
    }

    func setSubtitleDelayMs(_ offsetMs: Int64) {
        let clamped = max(-10_000, min(10_000, offsetMs))
        currentSubtitleDelayMs = clamped
        #if canImport(Libmpv) || canImport(MPVKit)
        stateLock.lock()
        let isMpvBackend = (backend == .mpv)
        stateLock.unlock()
        if isMpvBackend {
            mpvLifecycle.withActiveHandle { mpv in
                var seconds = Double(clamped) / 1000.0
                mpv_set_property(mpv, "sub-delay", MPV_FORMAT_DOUBLE, &seconds)
            }
        }
        #endif
    }

    func applySubUseMargins(_ enabled: Bool) {
        #if canImport(Libmpv) || canImport(MPVKit)
        stateLock.lock()
        let isMpvBackend = (backend == .mpv)
        stateLock.unlock()
        if isMpvBackend {
            mpvLifecycle.withActiveHandle { mpv in
                mpv_set_property_string(mpv, "sub-use-margins", enabled ? "yes" : "no")
            }
        }
        #else
        _ = enabled
        #endif
    }

    override func play() {
        switch backend {
        case .avPlayer:
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                self.avPlayer?.playImmediately(atRate: self.currentSpeed)
                self.updateNowPlayingInfo(isPlaying: true)
            }
        case .mpv:
            #if canImport(Libmpv) || canImport(MPVKit)
            mpvStateLock.lock()
            mpvPaused = false
            mpvStateLock.unlock()
            mpvLifecycle.withActiveHandle { mpv in
                var pauseFlag: Int32 = 0
                mpv_set_property(mpv, "pause", MPV_FORMAT_FLAG, &pauseFlag)
            }
            updateNowPlayingInfo(isPlaying: true)
            #endif
        case .none:
            break
        }
        engine?.updateSlotPlayWhenReady(slotId: slotId, playWhenReady: true, isPlaying: true)
    }

    override func pause() {
        switch backend {
        case .avPlayer:
            DispatchQueue.main.async { [weak self] in
                self?.avPlayer?.pause()
                self?.updateNowPlayingInfo(isPlaying: false)
            }
        case .mpv:
            #if canImport(Libmpv) || canImport(MPVKit)
            mpvStateLock.lock()
            mpvPaused = true
            mpvStateLock.unlock()
            mpvLifecycle.withActiveHandle { mpv in
                var pauseFlag: Int32 = 1
                mpv_set_property(mpv, "pause", MPV_FORMAT_FLAG, &pauseFlag)
            }
            updateNowPlayingInfo(isPlaying: false)
            #endif
        case .none:
            break
        }
        engine?.updateSlotPlayWhenReady(slotId: slotId, playWhenReady: false, isPlaying: false)
    }

    override func setPlayWhenReady(playWhenReady: Bool) {
        if playWhenReady { play() } else { pause() }
    }

    override func seekTo(positionMs: Int64) {
        let sec = Double(max(0, positionMs)) / 1000.0
        switch backend {
        case .avPlayer:
            let time = CMTime(seconds: sec, preferredTimescale: 1000)
            DispatchQueue.main.async { [weak self] in
                self?.avPlayer?.seek(to: time, toleranceBefore: .zero, toleranceAfter: .zero)
            }
        case .mpv:
            #if canImport(Libmpv) || canImport(MPVKit)
            mpvLifecycle.withActiveHandle { mpv in
                let secStr = String(format: "%.3f", sec)
                mpvCommand(mpv, args: ["seek", secStr, "absolute"])
            }
            #endif
        case .none:
            break
        }
    }

    override func stop() {
        stop(clearItems: true)
    }

    override func stop(clearItems: Bool) {
        _ = clearItems
        teardown(syncMain: true)
        engine?.updateSlotPlaybackStatus(
            slotId: slotId,
            status: .idle,
            isPlaying: false,
            isBuffering: false,
            isConnecting: false
        )
        engine?.notifyPlaybackActivityChanged()
    }

    func teardown(syncMain: Bool = true) {
        stateLock.lock()
        openGeneration &+= 1
        let loopbackToRevoke = activeSmbLoopbackUrl
        activeSmbLoopbackUrl = nil
        activeSmbFallbackUrl = nil
        stateLock.unlock()
        AppleSmbClient.shared.revokeStreamingLoopbackUrl(loopbackToRevoke)
        uninstallRemoteCommands(syncMain: syncMain)
        teardownBackends(syncMain: syncMain)
    }

    override func setVolume(volume: Float) {
        stateLock.lock()
        currentVolume = max(0.0, min(1.0, volume))
        stateLock.unlock()
        applyEffectiveVolume()
    }

    override func setAudioGainPercent(percent: Int32) {
        let clamped = PlaybackConstants.shared.clampAudioGainPercent(percent: percent)
        stateLock.lock()
        currentAudioGainPercent = clamped
        stateLock.unlock()
        engine?.updateSlotAudioGainPercent(slotId: slotId, percent: clamped)
        applyEffectiveVolume()
    }

    static func computeMpvVolumePercent(baseVolume: Float, audioGainPercent: Int32) -> Double {
        let clampedVol = Double(max(0.0, min(1.0, baseVolume)))
        let clampedGain = Double(PlaybackConstants.shared.clampAudioGainPercent(percent: audioGainPercent))
        return min(200.0, max(0.0, clampedVol * clampedGain))
    }

    static func computeAvPlayerVolume(baseVolume: Float, audioGainPercent: Int32) -> Float {
        let clampedVol = max(0.0, min(1.0, baseVolume))
        let clampedGain = Float(PlaybackConstants.shared.clampAudioGainPercent(percent: audioGainPercent)) / 100.0
        return min(1.0, max(0.0, clampedVol * clampedGain))
    }

    private func applyEffectiveVolume() {
        stateLock.lock()
        let vol = currentVolume
        let gain = currentAudioGainPercent
        stateLock.unlock()
        switch backend {
        case .avPlayer:
            let scaled = Self.computeAvPlayerVolume(baseVolume: vol, audioGainPercent: gain)
            DispatchQueue.main.async { [weak self] in
                guard let self, let player = self.avPlayer else { return }
                player.volume = scaled
            }
        case .mpv:
            #if canImport(Libmpv) || canImport(MPVKit)
            mpvLifecycle.withActiveHandle { mpv in
                var pct = Self.computeMpvVolumePercent(baseVolume: vol, audioGainPercent: gain)
                mpv_set_property(mpv, "volume", MPV_FORMAT_DOUBLE, &pct)
            }
            #endif
        case .none:
            break
        }
    }

    override func setPlaybackSpeed(speed: Float) {
        currentSpeed = speed
        switch backend {
        case .avPlayer:
            DispatchQueue.main.async { [weak self] in
                guard let self, let player = self.avPlayer, player.rate != 0 else { return }
                player.rate = speed
            }
        case .mpv:
            #if canImport(Libmpv) || canImport(MPVKit)
            mpvLifecycle.withActiveHandle { mpv in
                var sp = Double(speed)
                mpv_set_property(mpv, "speed", MPV_FORMAT_DOUBLE, &sp)
            }
            #endif
        case .none:
            break
        }
    }

    override func setAudioDelayMs(delayMs: Int64) {
        currentAudioDelayMs = delayMs
        #if canImport(Libmpv) || canImport(MPVKit)
        stateLock.lock()
        let isMpvBackend = (backend == .mpv)
        stateLock.unlock()
        if isMpvBackend {
            mpvLifecycle.withActiveHandle { mpv in
                var sec = Double(delayMs) / 1000.0
                mpv_set_property(mpv, "audio-delay", MPV_FORMAT_DOUBLE, &sec)
            }
        }
        #endif
    }

    override func setLoudnessMode(mode: BroadcastLoudnessMode) {
        currentLoudnessMode = mode
        #if canImport(Libmpv) || canImport(MPVKit)
        stateLock.lock()
        let isMpvBackend = (backend == .mpv)
        stateLock.unlock()
        if isMpvBackend {
            mpvLifecycle.withActiveHandle { mpv in
                let filter: String
                switch mode {
                case .off: filter = ""
                case .standard: filter = "lavfi=[loudnorm=I=-16:TP=-1.5:LRA=11]"
                case .speech: filter = "lavfi=[dynaudnorm=f=150:g=15]"
                case .night: filter = "lavfi=[acompressor=threshold=-18dB:ratio=4:attack=20:release=250]"
                default: filter = ""
                }
                mpv_set_property_string(mpv, "af", filter)
            }
        }
        #endif
    }

    override func selectTrack(type: TrackType, trackId: String?) {
        switch backend {
        case .avPlayer:
            selectAvPlayerTrack(type: type, trackId: trackId)
        case .mpv:
            #if canImport(Libmpv) || canImport(MPVKit)
            mpvLifecycle.withActiveHandle { mpv in
                let prop = type == .audio ? "aid" : "sid"
                let val = (trackId?.isEmpty == false) ? (trackId ?? "auto") : "no"
                mpv_set_property_string(mpv, prop, val)
                refreshMpvTracks(mpv)
            }
            #endif
        case .none:
            break
        }
    }

    override func setVideoDecoderOverride(mode: VideoDecoderMode?) {
        currentDecoderOverride = mode
        #if canImport(Libmpv) || canImport(MPVKit)
        stateLock.lock()
        let isMpvBackend = (backend == .mpv)
        stateLock.unlock()
        if isMpvBackend {
            mpvLifecycle.withActiveHandle { mpv in
                mpv_set_property_string(mpv, "hwdec", mode == .software ? "no" : "videotoolbox")
            }
        }
        #endif
    }

    override func snapshotDiagnostics() -> StreamDiagnosticsSnapshot {
        let st = engine?.slotState(slotId: slotId)
        var videoCodec = backend == .avPlayer ? "HLS/AVFoundation" : "libmpv"
        var audioMime = ""
        var audioChannels: Int32 = 2
        var audioSampleRate: Int32 = 48000
        var videoBitrateKbps: Int32 = 0
        var droppedFrames: Int32 = 0
        let decoderLabel: String

        if backend == .avPlayer {
            decoderLabel = "AVPlayer (VideoToolbox)"
            if let event = avPlayer?.currentItem?.accessLog()?.events.last, event.indicatedBitrate > 0 {
                videoBitrateKbps = Int32(event.indicatedBitrate / 1000.0)
            }
            if let event = avPlayer?.currentItem?.accessLog()?.events.last {
                droppedFrames = Int32(max(0, event.numberOfDroppedVideoFrames))
            }
        } else {
            if currentDecoderOverride == .software {
                decoderLabel = "MPVKit (Software FFmpeg + gpu-next)"
            } else {
                decoderLabel = "MPVKit (gpu-next / MoltenVK + VideoToolbox)"
            }
            #if canImport(Libmpv) || canImport(MPVKit)
            mpvLifecycle.withActiveHandle { mpv in
                if let vc = mpvGetString(mpv, "video-codec"), !vc.isEmpty {
                    videoCodec = vc
                }
                if let ac = mpvGetString(mpv, "audio-codec-name"), !ac.isEmpty {
                    audioMime = ac
                }
                let ch = mpvGetInt64(mpv, "audio-params/channel-count")
                if ch > 0 { audioChannels = Int32(ch) }
                let sr = mpvGetInt64(mpv, "audio-params/samplerate")
                if sr > 0 { audioSampleRate = Int32(sr) }
                let vb = mpvGetDouble(mpv, "video-bitrate")
                if vb > 0 { videoBitrateKbps = Int32(vb / 1000.0) }
                let drops = mpvGetInt64(mpv, "frame-drop-count")
                if drops >= 0 { droppedFrames = Int32(drops) }
            }
            #endif
        }

        let telemetry = engine?.formatTelemetry(forSlotId: slotId) ?? AppleFormatBadgeTelemetry()
        let effectiveAudioMime = audioMime.isEmpty ? telemetry.audioMime : audioMime
        let effectiveChannels = audioChannels > 0 ? audioChannels : max(2, telemetry.audioChannels)
        let effectiveSampleRate = audioSampleRate > 0 ? audioSampleRate : max(48000, telemetry.audioSampleRateHz)
        let effectiveHdr = (st?.hdrFormat ?? "SDR") != "SDR" ? (st?.hdrFormat ?? "SDR") : telemetry.hdrFormat

        return StreamDiagnosticsSnapshot(
            videoWidth: st?.videoWidth ?? telemetry.width,
            videoHeight: st?.videoHeight ?? telemetry.height,
            frameRate: st?.videoFpsFloat ?? telemetry.fps,
            videoMime: "",
            videoCodec: videoCodec,
            videoBitrateKbps: videoBitrateKbps,
            bitrateEstimated: false,
            audioMime: effectiveAudioMime,
            audioChannels: effectiveChannels,
            audioSampleRateHz: effectiveSampleRate,
            bufferedDurationMs: bufferedPositionMs(),
            droppedFrames: droppedFrames,
            decoderMode: decoderLabel,
            isLive: currentConfig?.isLive ?? true,
            playbackSpeed: currentSpeed,
            hdrFormat: effectiveHdr,
            audioUnderrunCount: 0,
            rebufferCount: 0,
            hdr10PlusPresent: telemetry.hdr10PlusPresent,
            dolbyVisionProfile: telemetry.dolbyVisionProfile,
            audioObjectFormat: telemetry.audioObjectFormat,
            isImaxEnhanced: telemetry.isImaxEnhanced,
            thermalStatus: 0
        )
    }

    override func currentPositionMs() -> KotlinLong? {
        switch backend {
        case .avPlayer:
            guard let player = avPlayer else { return nil }
            let sec = CMTimeGetSeconds(player.currentTime())
            guard sec.isFinite && sec >= 0 else { return nil }
            return KotlinLong(value: Int64(sec * 1000.0))
        case .mpv:
            #if canImport(Libmpv) || canImport(MPVKit)
            return mpvLifecycle.withActiveHandle { mpv -> KotlinLong? in
                var sec: Double = 0
                if mpv_get_property(mpv, "time-pos", MPV_FORMAT_DOUBLE, &sec) >= 0, sec.isFinite {
                    return KotlinLong(value: Int64(sec * 1000.0))
                }
                return nil
            } ?? nil
            #else
            return nil
            #endif
        case .none:
            return nil
        }
    }

    override func durationMs() -> KotlinLong? {
        switch backend {
        case .avPlayer:
            guard let item = avPlayer?.currentItem else { return nil }
            let sec = CMTimeGetSeconds(item.duration)
            guard sec.isFinite && sec > 0 else { return nil }
            return KotlinLong(value: Int64(sec * 1000.0))
        case .mpv:
            #if canImport(Libmpv) || canImport(MPVKit)
            return mpvLifecycle.withActiveHandle { mpv -> KotlinLong? in
                var sec: Double = 0
                if mpv_get_property(mpv, "duration", MPV_FORMAT_DOUBLE, &sec) >= 0, sec.isFinite && sec > 0 {
                    return KotlinLong(value: Int64(sec * 1000.0))
                }
                return nil
            } ?? nil
            #else
            return nil
            #endif
        case .none:
            return nil
        }
    }

    override func bufferedPositionMs() -> Int64 {
        switch backend {
        case .avPlayer:
            guard let range = avPlayer?.currentItem?.loadedTimeRanges.first?.timeRangeValue else { return 0 }
            let endSec = CMTimeGetSeconds(CMTimeAdd(range.start, range.duration))
            return endSec.isFinite ? Int64(endSec * 1000.0) : 0
        case .mpv:
            #if canImport(Libmpv) || canImport(MPVKit)
            return mpvLifecycle.withActiveHandle { mpv -> Int64 in
                var sec: Double = 0
                if mpv_get_property(mpv, "demuxer-cache-duration", MPV_FORMAT_DOUBLE, &sec) >= 0, sec.isFinite {
                    return Int64(sec * 1000.0)
                }
                return 0
            } ?? 0
            #else
            return 0
            #endif
        case .none:
            return 0
        }
    }

    override func currentLiveOffsetMs() -> KotlinLong? {
        switch backend {
        case .avPlayer:
            guard let item = avPlayer?.currentItem,
                  let range = item.seekableTimeRanges.last?.timeRangeValue else { return nil }
            let liveEdgeSec = CMTimeGetSeconds(CMTimeAdd(range.start, range.duration))
            let curSec = CMTimeGetSeconds(item.currentTime())
            guard liveEdgeSec.isFinite, curSec.isFinite else { return nil }
            return KotlinLong(value: max(0, Int64((liveEdgeSec - curSec) * 1000.0)))
        case .mpv:
            #if canImport(Libmpv) || canImport(MPVKit)
            return mpvLifecycle.withActiveHandle { mpv -> KotlinLong? in
                let cacheDur = mpvGetDouble(mpv, "demuxer-cache-duration")
                if cacheDur.isFinite && cacheDur > 0 {
                    return KotlinLong(value: Int64(cacheDur * 1000.0))
                }
                return nil
            } ?? nil
            #else
            return nil
            #endif
        case .none:
            return nil
        }
    }

    override func liveBehindOffsetMs() -> Int64 {
        currentLiveOffsetMs()?.int64Value ?? 0
    }

    override func jumpToLiveEdge() -> Bool {
        switch backend {
        case .avPlayer:
            guard let item = avPlayer?.currentItem else { return true }
            if let range = item.seekableTimeRanges.last?.timeRangeValue {
                let liveEdge = CMTimeAdd(range.start, range.duration)
                let target = CMTimeSubtract(liveEdge, CMTime(seconds: 1.5, preferredTimescale: 1000))
                let clamped = CMTimeMaximum(range.start, target)
                DispatchQueue.main.async { [weak self] in
                    self?.avPlayer?.seek(to: clamped, toleranceBefore: .zero, toleranceAfter: .zero)
                }
                return true
            }
            if let dur = durationMs()?.int64Value, dur > 0 {
                seekTo(positionMs: max(0, dur - 1500))
            }
            return true
        case .mpv:
            #if canImport(Libmpv) || canImport(MPVKit)
            if let dur = durationMs()?.int64Value, dur > 0 {
                seekTo(positionMs: max(0, dur - 1500))
            } else {
                mpvLifecycle.withActiveHandle { mpv in
                    mpvCommand(mpv, args: ["seek", "100", "absolute-percent"])
                }
            }
            #endif
            return true
        case .none:
            return true
        }
    }

    override func resetRetryFlags() { engine?.resetSlotRetryFlags(slotId: slotId) }
    override func markFormatFlipAttempted() { engine?.markSlotFormatFlipAttempted(slotId: slotId) }
    override func markAudioExtensionRetryAttempted() { engine?.markSlotAudioExtensionRetryAttempted(slotId: slotId) }
    override func markCodecRetryAttempted() { engine?.markSlotCodecRetryAttempted(slotId: slotId) }
    override func markJellyfinTranscodeFallbackAttempted() { engine?.markSlotJellyfinTranscodeFallbackAttempted(slotId: slotId) }
    override func ownsCapacityLease() -> Bool { true }

    #if !os(tvOS)
    func canStartPictureInPicture() -> Bool {
        guard backend == .avPlayer,
              AVPictureInPictureController.isPictureInPictureSupported(),
              let pip = pipController else { return false }
        return pip.isPictureInPicturePossible
    }

    func togglePictureInPicture() {
        DispatchQueue.main.async { [weak self] in
            guard let self, let pip = self.pipController else { return }
            if pip.isPictureInPictureActive {
                pip.stopPictureInPicture()
            } else if pip.isPictureInPicturePossible {
                pip.startPictureInPicture()
            }
        }
    }

    private func setupPipIfSupported(layer: AVPlayerLayer) {
        guard AVPictureInPictureController.isPictureInPictureSupported() else {
            pipController = nil
            return
        }
        if pipController?.playerLayer !== layer {
            pipController = AVPictureInPictureController(playerLayer: layer)
        }
    }
    #else
    private func setupPipIfSupported(layer: AVPlayerLayer) {
        _ = layer
    }
    #endif

    // MARK: - Backend Selection & Setup

    static func resolveBackendName(
        forUrlString urlString: String,
        preference: PlaybackEnginePreference,
        hasLibmpv: Bool,
        forcedFormat: StreamFormat = .auto,
        isMultiView: Bool = false,
        preferExtensionAudio: Bool = false,
        forceSoftwareDecoder: Bool = false,
        hasExternalSubtitles: Bool = false
    ) -> String {
        guard hasLibmpv else { return "AVPlayer" }
        if forceSoftwareDecoder || isMultiView || preferExtensionAudio {
            return "libmpv"
        }
        switch preference {
        case .compatibility:
            return "libmpv"
        case .primary:
            return "AVPlayer"
        default:
            if hasExternalSubtitles || forcedFormat == .progressiveTs || forcedFormat == .dash {
                return "libmpv"
            }
            let lower = urlString.lowercased()
            if lower.contains(".m3u8") || forcedFormat == .hls {
                return "AVPlayer"
            }
            // Raw MPEG-TS (.ts/.m2ts), fMP4 (.m4s/fmp4), MKV, Matroska, Samba-staged TS, and generic IPTV streams route to MPVKit.
            if lower.contains(".ts") || lower.contains(".m2ts") || lower.contains(".m4s") ||
                lower.contains("fmp4") || lower.contains("mpegts") {
                return "libmpv"
            }
            return "libmpv"
        }
    }

    private func shouldUseMpvBackend(url: URL, config: SlotPlaybackConfig) -> Bool {
        #if canImport(Libmpv) || canImport(MPVKit)
        let hasLibmpv = true
        #else
        let hasLibmpv = false
        #endif
        return Self.resolveBackendName(
            forUrlString: url.absoluteString,
            preference: config.engineConfig.playbackEnginePreference,
            hasLibmpv: hasLibmpv,
            forcedFormat: config.forcedFormat,
            isMultiView: config.isMultiView,
            preferExtensionAudio: config.preferExtensionAudio,
            forceSoftwareDecoder: config.videoDecoderOverride == .software,
            hasExternalSubtitles: !config.externalSubtitles.isEmpty
        ) == "libmpv"
    }

    private func buildRequestHeaders(resolved: ResolvedPlaybackRequest) -> [String: String] {
        var headers: [String: String] = [:]
        for (k, v) in resolved.headers {
            let ck = Self.stripCrlf(k)
            let cv = Self.stripCrlf(v)
            if !ck.isEmpty { headers[ck] = cv }
        }
        if !resolved.userAgent.isEmpty {
            headers["User-Agent"] = Self.stripCrlf(resolved.userAgent)
        }
        return headers
    }

    private func startAvPlayer(
        url: URL,
        headers: [String: String],
        config: SlotPlaybackConfig,
        renderView: AppleSlotRenderView?
    ) {
        guard AppleStreamSecurity.isAllowedPlaybackURL(url) else {
            engine?.emitSlotError(
                slotId: slotId,
                errorCode: .transportBlocked,
                localizedMessage: "Blocked unsupported stream URL scheme",
                httpStatusCode: nil,
                transportErrorMessage: "Blocked unsupported stream URL scheme",
                isBehindLiveWindow: false,
                isUnrecognizedFormat: true,
                isAudioDecoderError: false,
                isDecoderFailure: false,
                isCodecResourceExhausted: false,
                retryAfterHeader: nil
            )
            return
        }
        teardownBackends(syncMain: true)
        boundRenderView = renderView
        let needsAuthProxy = AppleOriginBoundAuthProxy.shouldProxy(url: url, headers: headers)
        let loadUrl: URL
        let effectiveAvHeaders: [String: String]
        var createdRouteId: String? = nil

        if needsAuthProxy {
            guard let registered = AppleOriginBoundAuthProxy.shared.registerRoute(targetUrl: url, headers: headers) else {
                engine?.emitSlotError(
                    slotId: slotId,
                    errorCode: .unavailable,
                    localizedMessage: "Failed to allocate local origin-bound auth proxy",
                    httpStatusCode: nil,
                    transportErrorMessage: "Failed to allocate local origin-bound auth proxy",
                    isBehindLiveWindow: false,
                    isUnrecognizedFormat: false,
                    isAudioDecoderError: false,
                    isDecoderFailure: false,
                    isCodecResourceExhausted: false,
                    retryAfterHeader: nil
                )
                return
            }
            createdRouteId = registered.routeId
            loadUrl = registered.proxyUrl
            effectiveAvHeaders = AppleStreamSecurity.nonSensitiveHeaders(from: headers)
        } else {
            loadUrl = url
            effectiveAvHeaders = headers
        }

        stateLock.lock()
        backend = .avPlayer
        activeProxyRouteId = createdRouteId
        stateLock.unlock()
        engine?.updateSlotEngineBackend(slotId: slotId, backendName: "AVPlayer")

        var options: [String: Any] = [:]
        if !effectiveAvHeaders.isEmpty {
            options["AVURLAssetHTTPHeaderFieldsKey"] = effectiveAvHeaders
        }
        let asset = AVURLAsset(url: loadUrl, options: options)
        let item = AVPlayerItem(asset: asset)
        let player = AVPlayer(playerItem: item)
        let effectiveVolume = config.isMultiView
            ? Float(0.0)
            : Self.computeAvPlayerVolume(baseVolume: currentVolume, audioGainPercent: currentAudioGainPercent)
        player.volume = effectiveVolume
        player.allowsExternalPlayback = !config.isMultiView

        if let renderView {
            let bgOnly = (engine?.backgroundAudioOnly == true)
            renderView.avPlayerLayer.isHidden = bgOnly
            renderView.avPlayerLayer.player = bgOnly ? nil : player
            renderView.avPlayerLayer.videoGravity = Self.videoGravity(for: currentAspectMode)
            setupPipIfSupported(layer: renderView.avPlayerLayer)
        }

        statusObserver = item.observe(\.status, options: [.new]) { [weak self] item, _ in
            self?.handleAvItemStatusChange(item)
        }
        rateObserver = player.observe(\.timeControlStatus, options: [.new]) { [weak self] player, _ in
            guard let self else { return }
            let playing = player.timeControlStatus == .playing
            let buffering = player.timeControlStatus == .waitingToPlayAtSpecifiedRate
            self.engine?.updateSlotPlaybackStatus(
                slotId: self.slotId,
                status: playing ? .ready : (buffering ? .buffering : .ready),
                isPlaying: playing,
                isBuffering: buffering,
                isConnecting: false
            )
            self.updateNowPlayingInfo(isPlaying: playing)
            if playing {
                self.engine?.updateSlotFirstFrame(slotId: self.slotId, streamUrl: self.currentUrl)
            }
        }
        endObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self] _ in
            guard let self else { return }
            self.engine?.notifyStreamEnded(slotId: self.slotId)
        }
        errorObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemFailedToPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self] note in
            let err = note.userInfo?[AVPlayerItemFailedToPlayToEndTimeErrorKey] as? NSError
            self?.reportAvError(err, item: note.object as? AVPlayerItem)
        }

        avPlayer = player
        if let startMs = config.startPositionMs?.int64Value, startMs > 0 {
            let t = CMTime(seconds: Double(startMs) / 1000.0, preferredTimescale: 1000)
            player.seek(to: t)
        }
        if config.playWhenReady {
            player.playImmediately(atRate: currentSpeed)
        }
        updateNowPlayingInfo(isPlaying: config.playWhenReady)
    }

    private func handleAvItemStatusChange(_ item: AVPlayerItem) {
        switch item.status {
        case .readyToPlay:
            let size = item.presentationSize
            Task { @MainActor [weak self] in
                guard let self else { return }
                let metrics = await self.inspectAvMetrics(item: item)
                let w = size.width > 0 ? Int32(size.width) : 0
                let h = size.height > 0 ? Int32(size.height) : 0
                if w > 0 && h > 0 {
                    self.engine?.updateSlotVideoFormat(
                        slotId: self.slotId,
                        width: w,
                        height: h,
                        fps: Int32(metrics.fps.rounded()),
                        fpsFloat: metrics.fps,
                        displayAspectRatio: Float(size.width / size.height),
                        hdrFormat: metrics.hdr
                    )
                    self.applyDisplayCriteriaAfrIfNeeded(fps: metrics.fps, hdrFormat: metrics.hdr, width: w, height: h)
                }
                let doviMode = self.currentConfig?.engineConfig.doviProfile7Mode.name ?? ""
                let tel = AppleStreamFormatClassifier.classify(
                    gamma: metrics.hdr,
                    videoCodec: metrics.videoSubType,
                    audioCodec: metrics.audioCodec,
                    audioCodecDesc: metrics.audioCodec,
                    audioTrackTitle: metrics.audioTitle,
                    audioChannels: metrics.audioChannels,
                    audioSampleRateHz: metrics.audioSampleRateHz,
                    mediaTitle: "",
                    aspectRatio: (w > 0 && h > 0) ? Float(Double(w) / Double(h)) : 0,
                    width: w,
                    height: h,
                    fps: metrics.fps,
                    doviConversionMode: doviMode
                )
                self.engine?.updateFormatTelemetry(slotId: self.slotId, tel, bumpRevision: w > 0 && h > 0)
            }
            engine?.updateSlotSeekable(slotId: slotId, isSeekable: !item.seekableTimeRanges.isEmpty)
            refreshAvTracks(item: item)
            engine?.updateSlotPlaybackStatus(
                slotId: slotId,
                status: .ready,
                isPlaying: avPlayer?.rate ?? 0 > 0,
                isBuffering: false,
                isConnecting: false
            )
            engine?.updateSlotFirstFrame(slotId: slotId, streamUrl: currentUrl)
        case .failed:
            reportAvError(item.error as NSError?, item: item)
        default:
            break
        }
    }

    private func inspectAvMetrics(item: AVPlayerItem) async -> (
        fps: Float,
        hdr: String,
        videoSubType: String,
        audioCodec: String,
        audioTitle: String,
        audioChannels: Int32,
        audioSampleRateHz: Int32
    ) {
        var nominalFps: Float = 0
        var hdr = "SDR"
        var videoSubType = ""
        if let tracks = try? await item.asset.loadTracks(withMediaType: .video),
           let videoTrack = tracks.first {
            nominalFps = (try? await videoTrack.load(.nominalFrameRate)) ?? 0
            if let descs = try? await videoTrack.load(.formatDescriptions), let desc = descs.first {
                let subType = CMFormatDescriptionGetMediaSubType(desc)
                videoSubType = Self.fourCCString(subType)
                if let exts = CMFormatDescriptionGetExtensions(desc) as? [String: Any],
                   let transfer = exts[kCVImageBufferTransferFunctionKey as String] as? String {
                    if transfer == (kCVImageBufferTransferFunction_ITU_R_2100_HLG as String) {
                        hdr = "HLG"
                    } else if transfer == (kCVImageBufferTransferFunction_SMPTE_ST_2084_PQ as String) {
                        // 'dvh1' / 'dvhe' / 'dvav' / 'dva1' indicate Dolby Vision
                        let isDv = (subType == 0x64766831 || subType == 0x64766865 || subType == 0x64766176 || subType == 0x64766131)
                        hdr = isDv ? "Dolby Vision" : "HDR10"
                    }
                }
            }
        }
        var audioCodec = ""
        var audioTitle = ""
        var audioChannels: Int32 = 2
        var audioSampleRateHz: Int32 = 48000
        if let audioTracks = try? await item.asset.loadTracks(withMediaType: .audio),
           let aTrack = audioTracks.first {
            if let descs = try? await aTrack.load(.formatDescriptions), let desc = descs.first {
                audioCodec = Self.fourCCString(CMFormatDescriptionGetMediaSubType(desc))
                if let asbd = CMAudioFormatDescriptionGetStreamBasicDescription(desc)?.pointee {
                    if asbd.mChannelsPerFrame > 0 { audioChannels = Int32(asbd.mChannelsPerFrame) }
                    if asbd.mSampleRate > 0 { audioSampleRateHz = Int32(asbd.mSampleRate) }
                }
            }
        }
        if let group = try? await item.asset.loadMediaSelectionGroup(for: .audible),
           let selected = item.currentMediaSelection.selectedMediaOption(in: group) {
            audioTitle = selected.displayName
        }
        return (nominalFps > 0 ? nominalFps : 0, hdr, videoSubType, audioCodec, audioTitle, audioChannels, audioSampleRateHz)
    }

    private static func fourCCString(_ code: FourCharCode) -> String {
        let bytes: [UInt8] = [
            UInt8((code >> 24) & 0xff),
            UInt8((code >> 16) & 0xff),
            UInt8((code >> 8) & 0xff),
            UInt8(code & 0xff)
        ]
        return String(bytes: bytes, encoding: .ascii)?.trimmingCharacters(in: .controlCharacters) ?? ""
    }

    private func reportAvError(_ error: NSError?, item: AVPlayerItem?) {
        let avPosMs: Int64?
        if let player = avPlayer {
            let sec = CMTimeGetSeconds(player.currentTime())
            avPosMs = (sec.isFinite && sec > 0) ? Int64(sec * 1000.0) : nil
        } else {
            avPosMs = nil
        }
        if attemptSmbHttpFallbackIfEligible(resumePositionMs: avPosMs) {
            return
        }
        let httpStatus = Self.extractAvHttpStatus(error: error, item: item)
        let isAtsBlock = Self.isAppTransportSecurityError(error)
        let msg = error?.localizedDescription ?? "Stream playback failed"
        engine?.emitSlotError(
            slotId: slotId,
            errorCode: isAtsBlock ? .transportBlocked : .unavailable,
            localizedMessage: msg,
            httpStatusCode: httpStatus.map { KotlinInt(value: $0) },
            transportErrorMessage: msg,
            isBehindLiveWindow: false,
            isUnrecognizedFormat: (error?.domain == AVFoundationErrorDomain),
            isAudioDecoderError: false,
            isDecoderFailure: false,
            isCodecResourceExhausted: false,
            retryAfterHeader: nil
        )
    }

    static func extractAvHttpStatus(error: NSError?, item: AVPlayerItem?) -> Int32? {
        if let events = item?.errorLog()?.events {
            for event in events.reversed() {
                let code = event.errorStatusCode
                if code >= 400 && code <= 599 {
                    return Int32(code)
                }
            }
        }
        var current: NSError? = error
        var depth = 0
        while let err = current, depth < 6 {
            if let resp = err.userInfo["HTTPResponse"] as? HTTPURLResponse,
               resp.statusCode >= 400 && resp.statusCode <= 599 {
                return Int32(resp.statusCode)
            }
            if err.domain == "NSHTTPPropertyStatusCodeKey" || err.domain == "CoreMediaErrorDomain" {
                // CoreMedia often wraps -12660 (403), -12661 (404), -12938 (404)
                switch err.code {
                case -12660: return 403
                case -12661, -12938: return 404
                default: break
                }
            }
            if let statusNum = err.userInfo["statusCode"] as? Int, statusNum >= 400 && statusNum <= 599 {
                return Int32(statusNum)
            }
            current = err.userInfo[NSUnderlyingErrorKey] as? NSError
            depth += 1
        }
        return nil
    }

    private static func isAppTransportSecurityError(_ error: NSError?) -> Bool {
        var current: NSError? = error
        var depth = 0
        while let err = current, depth < 6 {
            if err.domain == NSURLErrorDomain && err.code == NSURLErrorAppTransportSecurityRequiresSecureConnection {
                return true
            }
            current = err.userInfo[NSUnderlyingErrorKey] as? NSError
            depth += 1
        }
        return false
    }

    private func refreshAvTracks(item: AVPlayerItem) {
        Task { @MainActor [weak self] in
            guard let self else { return }
            var audioOpts: [MediaTrackOption] = []
            var subOpts: [MediaTrackOption] = []
            if let audioGroup = try? await item.asset.loadMediaSelectionGroup(for: .audible) {
                let selected = item.currentMediaSelection.selectedMediaOption(in: audioGroup)
                for (idx, opt) in audioGroup.options.enumerated() {
                    audioOpts.append(
                        AppleModelBuilders.shared.makeMediaTrackOption(
                            groupIndex: 0,
                            trackIndex: Int32(idx),
                            label: opt.displayName,
                            language: opt.locale?.identifier ?? "",
                            isSelected: opt == selected,
                            trackType: 1,
                            rawLabel: opt.displayName,
                            channelCount: 2,
                            mimeType: "",
                            isDefault: idx == 0,
                            trackId: "av:audio:\(idx)"
                        )
                    )
                }
            }
            if let textGroup = try? await item.asset.loadMediaSelectionGroup(for: .legible) {
                let selected = item.currentMediaSelection.selectedMediaOption(in: textGroup)
                for (idx, opt) in textGroup.options.enumerated() {
                    subOpts.append(
                        AppleModelBuilders.shared.makeMediaTrackOption(
                            groupIndex: 1,
                            trackIndex: Int32(idx),
                            label: opt.displayName,
                            language: opt.locale?.identifier ?? "",
                            isSelected: opt == selected,
                            trackType: 3,
                            rawLabel: opt.displayName,
                            channelCount: 0,
                            mimeType: "",
                            isDefault: idx == 0,
                            trackId: "av:sub:\(idx)"
                        )
                    )
                }
            }
            self.engine?.updateSlotTracks(slotId: self.slotId, audioTracks: audioOpts, subtitleTracks: subOpts)
        }
    }

    private func selectAvPlayerTrack(type: TrackType, trackId: String?) {
        guard let item = avPlayer?.currentItem else { return }
        let char: AVMediaCharacteristic = type == .audio ? .audible : .legible
        Task { @MainActor [weak self] in
            guard let self, let group = try? await item.asset.loadMediaSelectionGroup(for: char) else { return }
            guard let trackId, !trackId.isEmpty,
                  let idxStr = trackId.split(separator: ":").last,
                  let idx = Int(idxStr),
                  idx >= 0 && idx < group.options.count else {
                item.select(nil, in: group)
                self.refreshAvTracks(item: item)
                return
            }
            item.select(group.options[idx], in: group)
            self.refreshAvTracks(item: item)
        }
    }

    private func startMpv(
        url: URL,
        headers: [String: String],
        config: SlotPlaybackConfig,
        renderView: AppleSlotRenderView?
    ) {
        guard AppleStreamSecurity.isAllowedPlaybackURL(url) else {
            engine?.emitSlotError(
                slotId: slotId,
                errorCode: .transportBlocked,
                localizedMessage: "Blocked unsupported stream URL scheme",
                httpStatusCode: nil,
                transportErrorMessage: "Blocked unsupported stream URL scheme",
                isBehindLiveWindow: false,
                isUnrecognizedFormat: true,
                isAudioDecoderError: false,
                isDecoderFailure: false,
                isCodecResourceExhausted: false,
                retryAfterHeader: nil
            )
            return
        }
        teardownBackends(syncMain: true)
        boundRenderView = renderView
        #if canImport(Libmpv) || canImport(MPVKit)
        let needsAuthProxy = AppleOriginBoundAuthProxy.shouldProxy(url: url, headers: headers)
        let loadUrl: URL
        let effectiveMpvHeaders: [String: String]
        var createdRouteId: String? = nil

        if needsAuthProxy {
            guard let registered = AppleOriginBoundAuthProxy.shared.registerRoute(targetUrl: url, headers: headers) else {
                engine?.emitSlotError(
                    slotId: slotId,
                    errorCode: .unavailable,
                    localizedMessage: "Failed to start origin-bound transport proxy",
                    httpStatusCode: nil,
                    transportErrorMessage: "Origin-bound transport proxy unavailable",
                    isBehindLiveWindow: false,
                    isUnrecognizedFormat: false,
                    isAudioDecoderError: false,
                    isDecoderFailure: false,
                    isCodecResourceExhausted: false,
                    retryAfterHeader: nil
                )
                return
            }
            createdRouteId = registered.routeId
            loadUrl = registered.proxyUrl
            effectiveMpvHeaders = AppleStreamSecurity.nonSensitiveHeaders(from: headers)
        } else {
            loadUrl = url
            effectiveMpvHeaders = headers
        }

        stateLock.lock()
        backend = .mpv
        activeProxyRouteId = createdRouteId
        stateLock.unlock()

        let profile = AppleMpvOptionBuilder.build(
            url: loadUrl,
            engineConfig: config.engineConfig,
            isHdmiOutput: AppleMpvOptionBuilder.isHdmiRouteActive(),
            isMultiView: config.isMultiView,
            videoDecoderOverride: config.videoDecoderOverride,
            startPositionMs: config.startPositionMs?.int64Value,
            playWhenReady: config.playWhenReady,
            subUseMargins: engine?.subUseMargins ?? false
        )

        renderView?.avPlayerLayer.isHidden = true
        renderView?.avPlayerLayer.player = nil
        renderView?.configureMetalLayerForHdr(enabled: !config.isMultiView)

        mpvStateLock.lock()
        lastObservedHttpStatus = nil
        lastObservedRetryAfter = nil
        mpvPaused = !config.playWhenReady
        mpvBuffering = false
        mpvStateLock.unlock()

        guard let mpv = mpv_create() else {
            if let createdRouteId {
                AppleOriginBoundAuthProxy.shared.revokeRoute(createdRouteId)
                stateLock.lock()
                if activeProxyRouteId == createdRouteId { activeProxyRouteId = nil }
                backend = .none
                stateLock.unlock()
            }
            engine?.emitSlotError(
                slotId: slotId,
                errorCode: .codecExhausted,
                localizedMessage: "Failed to create libmpv player",
                httpStatusCode: nil,
                transportErrorMessage: nil,
                isBehindLiveWindow: false,
                isUnrecognizedFormat: false,
                isAudioDecoderError: false,
                isDecoderFailure: true,
                isCodecResourceExhausted: true,
                retryAfterHeader: nil
            )
            return
        }

        if let renderView {
            let layerAddress = Int(bitPattern: Unmanaged.passUnretained(renderView.metalLayer).toOpaque())
            var wid = Int64(layerAddress)
            let widRc = mpv_set_option(mpv, "wid", MPV_FORMAT_INT64, &wid)
            if widRc < 0 {
                let errMsg = String(cString: mpv_error_string(widRc))
                Self.mpvLogger.error("mpv_set_option(wid) failed (\(widRc)): \(errMsg, privacy: .public)")
            }
        }
        for (optKey, optVal) in profile.options {
            if needsAuthProxy && optKey == "stream-lavf-o" {
                continue
            }
            setMpvOption(mpv, optKey, optVal)
        }
        setMpvOption(mpv, "load-unsafe-playlists", "no")
        setMpvOption(mpv, "input-default-bindings", "no")
        if let ua = effectiveMpvHeaders["User-Agent"], !ua.isEmpty {
            setMpvOption(mpv, "user-agent", Self.stripCrlf(ua))
        }
        let headerFields = effectiveMpvHeaders
            .filter { $0.key.lowercased() != "user-agent" }
            .map { "\(Self.stripCrlf($0.key)): \(Self.stripCrlf($0.value))" }
        if !headerFields.isEmpty {
            setMpvStringArrayOption(mpv, name: "http-header-fields", values: headerFields)
        }

        mpv_request_log_messages(mpv, "v")

        guard mpv_initialize(mpv) >= 0 else {
            mpv_terminate_destroy(mpv)
            if let createdRouteId {
                AppleOriginBoundAuthProxy.shared.revokeRoute(createdRouteId)
                stateLock.lock()
                if activeProxyRouteId == createdRouteId { activeProxyRouteId = nil }
                backend = .none
                stateLock.unlock()
            }
            engine?.emitSlotError(
                slotId: slotId,
                errorCode: .codecExhausted,
                localizedMessage: "libmpv initialization failed",
                httpStatusCode: nil,
                transportErrorMessage: nil,
                isBehindLiveWindow: false,
                isUnrecognizedFormat: false,
                isAudioDecoderError: false,
                isDecoderFailure: true,
                isCodecResourceExhausted: true,
                retryAfterHeader: nil
            )
            return
        }

        let keptRenderView = renderView
        let lifecycleGeneration = mpvLifecycle.attach(
            resources: AppleMpvLifecycleCoordinator.AttachedResources(
                handle: mpv,
                renderContext: nil,
                wakeupHandle: { handle in mpv_wakeup(handle) },
                freeRenderContext: nil,
                destroyHandle: { handle in
                    mpv_terminate_destroy(handle)
                    if let keptRenderView {
                        DispatchQueue.main.async {
                            _ = keptRenderView
                        }
                    }
                }
            )
        )

        engine?.updateSlotEngineBackend(slotId: slotId, backendName: "libmpv")
        mpvLifecycle.withActiveHandle { handle in
            applyMpvAspect(handle, aspectMode: currentAspectMode)
        }
        if config.isMultiView {
            stateLock.lock()
            currentVolume = 0.0
            stateLock.unlock()
        }
        applyEffectiveVolume()
        setLoudnessMode(mode: currentLoudnessMode)
        if let offsetMs = engine?.captionOffsetMs, offsetMs != 0 {
            setSubtitleDelayMs(offsetMs)
        }
        startMpvEventLoop(generation: lifecycleGeneration)
        mpvLifecycle.withActiveHandle { handle in
            mpvCommand(handle, args: ["loadfile", loadUrl.absoluteString, "replace"])
        }
        updateNowPlayingInfo(isPlaying: config.playWhenReady)
        #else
        startAvPlayer(url: url, headers: headers, config: config, renderView: renderView)
        #endif
    }

    #if canImport(Libmpv) || canImport(MPVKit)
    private static let mpvLogger = Logger(subsystem: "com.dialbird.app", category: "ApplePlaybackEngine")

    @discardableResult
    private func setMpvOption(_ mpv: OpaquePointer, _ key: String, _ value: String) -> Int32 {
        let rc = mpv_set_option_string(mpv, key, value)
        if rc < 0 {
            let errMsg = String(cString: mpv_error_string(rc))
            Self.mpvLogger.error("mpv_set_option_string(\(key, privacy: .public)) failed (\(rc)): \(errMsg, privacy: .public)")
        }
        return rc
    }

    private func setMpvStringArrayOption(_ mpv: OpaquePointer, name: String, values: [String]) {
        var cStrings: [UnsafeMutablePointer<CChar>?] = values.map { strdup($0) }
        defer {
            for ptr in cStrings where ptr != nil {
                free(ptr)
            }
        }
        var nodes = cStrings.map { ptr -> mpv_node in
            var n = mpv_node()
            n.format = MPV_FORMAT_STRING
            n.u.string = ptr
            return n
        }
        nodes.withUnsafeMutableBufferPointer { buf in
            var nodeList = mpv_node_list(
                num: Int32(buf.count),
                values: buf.baseAddress,
                keys: nil
            )
            withUnsafeMutablePointer(to: &nodeList) { listPtr in
                var rootNode = mpv_node()
                rootNode.format = MPV_FORMAT_NODE_ARRAY
                rootNode.u.list = listPtr
                let rc = mpv_set_option(mpv, name, MPV_FORMAT_NODE, &rootNode)
                if rc < 0 {
                    let errMsg = String(cString: mpv_error_string(rc))
                    Self.mpvLogger.error("mpv_set_option(\(name, privacy: .public)) failed (\(rc)): \(errMsg, privacy: .public)")
                }
            }
        }
    }

    private func applyMpvAspect(_ mpv: OpaquePointer, aspectMode: VideoAspectMode) {
        switch aspectMode {
        case .fit:
            mpv_set_property_string(mpv, "panscan", "0.0")
            mpv_set_property_string(mpv, "video-aspect-override", "-1")
        case .fill:
            mpv_set_property_string(mpv, "panscan", "1.0")
            mpv_set_property_string(mpv, "video-aspect-override", "-1")
        case .ratio169:
            mpv_set_property_string(mpv, "panscan", "0.0")
            mpv_set_property_string(mpv, "video-aspect-override", "16:9")
        case .ratio43:
            mpv_set_property_string(mpv, "panscan", "0.0")
            mpv_set_property_string(mpv, "video-aspect-override", "4:3")
        default:
            break
        }
    }

    private func mpvCommand(_ mpv: OpaquePointer, args: [String]) {
        var cStrings = args.map { strdup($0) }
        cStrings.append(nil)
        defer {
            for ptr in cStrings where ptr != nil {
                free(ptr)
            }
        }
        var constPtrs = cStrings.map { UnsafePointer($0) }
        mpv_command_async(mpv, 0, &constPtrs)
    }

    private func startMpvEventLoop(generation: UInt64) {
        mpvLifecycle.withActiveHandle { mpv in
            mpv_observe_property(mpv, 1, "pause", MPV_FORMAT_FLAG)
            mpv_observe_property(mpv, 2, "paused-for-cache", MPV_FORMAT_FLAG)
            mpv_observe_property(mpv, 3, "width", MPV_FORMAT_INT64)
            mpv_observe_property(mpv, 4, "height", MPV_FORMAT_INT64)
            mpv_observe_property(mpv, 5, "seekable", MPV_FORMAT_FLAG)
            mpv_observe_property(mpv, 6, "sub-text", MPV_FORMAT_STRING)
            mpv_observe_property(mpv, 7, "video-params/colormatrix", MPV_FORMAT_STRING)
            mpv_observe_property(mpv, 8, "video-params/primaries", MPV_FORMAT_STRING)
            mpv_observe_property(mpv, 9, "video-params/gamma", MPV_FORMAT_STRING)
            mpv_observe_property(mpv, 10, "video-codec", MPV_FORMAT_STRING)
            mpv_observe_property(mpv, 11, "audio-codec-name", MPV_FORMAT_STRING)
            mpv_observe_property(mpv, 12, "aid", MPV_FORMAT_INT64)
        }

        mpvLifecycle.runEventLoop(generation: generation) { [weak self] mpv, shouldContinue in
            while shouldContinue() {
                guard let event = mpv_wait_event(mpv, 0.25) else { continue }
                if !shouldContinue() { break }
                guard let self else { break }
                let id = event.pointee.event_id
                switch id {
                case MPV_EVENT_NONE:
                    continue
                case MPV_EVENT_LOG_MESSAGE:
                    if let msgPtr = event.pointee.data?.assumingMemoryBound(to: mpv_event_log_message.self),
                       let textPtr = msgPtr.pointee.text {
                        let line = String(cString: textPtr)
                        let parsed = Self.extractMpvHttpDiagnostics(from: line)
                        if parsed.status != nil || parsed.retryAfter != nil {
                            self.mpvStateLock.lock()
                            if let st = parsed.status { self.lastObservedHttpStatus = st }
                            if let ra = parsed.retryAfter { self.lastObservedRetryAfter = ra }
                            self.mpvStateLock.unlock()
                        }
                    }
                case MPV_EVENT_FILE_LOADED:
                    self.attachExternalSubtitlesToMpv(mpv)
                    fallthrough
                case MPV_EVENT_PLAYBACK_RESTART:
                    guard shouldContinue() else { break }
                    let paused = self.mpvGetFlag(mpv, "pause")
                    self.mpvStateLock.lock()
                    self.mpvPaused = paused
                    let buffering = self.mpvBuffering
                    self.mpvStateLock.unlock()
                    self.engine?.updateSlotPlaybackStatus(
                        slotId: self.slotId,
                        status: buffering ? .buffering : .ready,
                        isPlaying: !paused && !buffering,
                        isBuffering: buffering,
                        isConnecting: false
                    )
                    self.engine?.updateSlotFirstFrame(slotId: self.slotId, streamUrl: self.currentUrl)
                    self.refreshMpvTracks(mpv)
                    self.refreshMpvFormatTelemetry(mpv, bumpRevision: true)
                    self.updateNowPlayingInfo(isPlaying: !paused)
                case MPV_EVENT_END_FILE:
                    if let endPtr = event.pointee.data?.assumingMemoryBound(to: mpv_event_end_file.self) {
                        let endInfo = endPtr.pointee
                        if endInfo.reason == MPV_END_FILE_REASON_ERROR {
                            var mpvResumeMs: Int64? = nil
                            var sec: Double = 0
                            if mpv_get_property(mpv, "time-pos", MPV_FORMAT_DOUBLE, &sec) >= 0,
                               sec.isFinite && sec > 0 {
                                mpvResumeMs = Int64(sec * 1000.0)
                            }
                            if self.attemptSmbHttpFallbackIfEligible(resumePositionMs: mpvResumeMs) {
                                continue
                            }

                            let errCode = endInfo.error != 0 ? endInfo.error : event.pointee.error
                            let msg = errCode < 0 ? String(cString: mpv_error_string(errCode)) : "Stream playback error"
                            self.mpvStateLock.lock()
                            let httpStatus = self.lastObservedHttpStatus
                            let retryAfter = self.lastObservedRetryAfter
                            self.mpvStateLock.unlock()
                            self.engine?.emitSlotError(
                                slotId: self.slotId,
                                errorCode: .unavailable,
                                localizedMessage: msg,
                                httpStatusCode: httpStatus.map { KotlinInt(value: $0) },
                                transportErrorMessage: msg,
                                isBehindLiveWindow: false,
                                isUnrecognizedFormat: false,
                                isAudioDecoderError: false,
                                isDecoderFailure: false,
                                isCodecResourceExhausted: false,
                                retryAfterHeader: retryAfter
                            )
                        } else if endInfo.reason == MPV_END_FILE_REASON_EOF {
                            self.engine?.notifyStreamEnded(slotId: self.slotId)
                        }
                    }
                case MPV_EVENT_PROPERTY_CHANGE:
                    guard shouldContinue() else { break }
                    self.handleMpvPropertyEvent(mpv, event: event)
                case MPV_EVENT_SHUTDOWN:
                    return
                default:
                    break
                }
            }
        }
    }

    private func attachExternalSubtitlesToMpv(_ mpv: OpaquePointer) {
        guard let subs = currentConfig?.externalSubtitles, !subs.isEmpty else { return }
        for sub in subs where !sub.url.isEmpty {
            guard AppleStreamSecurity.isAllowedPlaybackURLString(sub.url) else { continue }
            let mode = sub.isDefault ? "select" : "auto"
            let title = sub.label.isEmpty ? sub.language : sub.label
            mpvCommand(mpv, args: ["sub-add", sub.url, mode, title, sub.language])
        }
    }

    private func handleMpvPropertyEvent(_ mpv: OpaquePointer, event: UnsafePointer<mpv_event>) {
        guard let prop = event.pointee.data?.assumingMemoryBound(to: mpv_event_property.self).pointee,
              let namePtr = prop.name else { return }
        let name = String(cString: namePtr)
        switch name {
        case "pause":
            let paused = (prop.data?.assumingMemoryBound(to: Int32.self).pointee ?? 0) != 0
            mpvStateLock.lock()
            mpvPaused = paused
            let buffering = mpvBuffering
            mpvStateLock.unlock()
            engine?.updateSlotPlayWhenReady(slotId: slotId, playWhenReady: !paused, isPlaying: !paused && !buffering)
            updateNowPlayingInfo(isPlaying: !paused)
        case "paused-for-cache":
            let buffering = (prop.data?.assumingMemoryBound(to: Int32.self).pointee ?? 0) != 0
            mpvStateLock.lock()
            mpvBuffering = buffering
            let paused = mpvPaused
            mpvStateLock.unlock()
            engine?.updateSlotPlaybackStatus(
                slotId: slotId,
                status: buffering ? .buffering : .ready,
                isPlaying: !buffering && !paused,
                isBuffering: buffering,
                isConnecting: false
            )
        case "width", "height":
            var w: Int64 = 0
            var h: Int64 = 0
            mpv_get_property(mpv, "width", MPV_FORMAT_INT64, &w)
            mpv_get_property(mpv, "height", MPV_FORMAT_INT64, &h)
            if w > 0 && h > 0 {
                let estFps = mpvGetDouble(mpv, "estimated-vf-fps")
                let containerFps = mpvGetDouble(mpv, "container-fps")
                let rawFps = estFps > 0 ? estFps : (containerFps > 0 ? containerFps : 0)
                let fpsFloat = Float(rawFps)
                let fpsInt = Int32(rawFps.rounded())
                let tel = refreshMpvFormatTelemetry(mpv, bumpRevision: true)
                let hdr = tel.hdrFormat
                engine?.updateSlotVideoFormat(
                    slotId: slotId,
                    width: Int32(w),
                    height: Int32(h),
                    fps: fpsInt,
                    fpsFloat: fpsFloat,
                    displayAspectRatio: Float(Double(w) / Double(h)),
                    hdrFormat: hdr
                )
                if hdr != "SDR" {
                    DispatchQueue.main.async { [weak self] in
                        self?.boundRenderView?.configureMetalLayerForHdr(enabled: true)
                    }
                }
                applyDisplayCriteriaAfrIfNeeded(fps: fpsFloat, hdrFormat: hdr, width: Int32(w), height: Int32(h))
            }
        case "video-params/colormatrix", "video-params/primaries", "video-params/gamma", "video-codec":
            _ = refreshMpvFormatTelemetry(mpv, bumpRevision: true)
        case "audio-codec-name", "aid":
            _ = refreshMpvFormatTelemetry(mpv, bumpRevision: false)
        case "seekable":
            let seekable = (prop.data?.assumingMemoryBound(to: Int32.self).pointee ?? 0) != 0
            engine?.updateSlotSeekable(slotId: slotId, isSeekable: seekable)
        case "sub-text":
            let textPtr = prop.data?.assumingMemoryBound(to: UnsafePointer<CChar>?.self).pointee
            let txt = textPtr.map { String(cString: $0) } ?? ""
            let cues = txt.isEmpty ? [] : [AppleModelBuilders.shared.makeTextCue(text: txt)]
            engine?.updateSlotCues(slotId: slotId, cues: cues)
        default:
            break
        }
    }

    @discardableResult
    private func refreshMpvFormatTelemetry(_ mpv: OpaquePointer, bumpRevision: Bool) -> AppleFormatBadgeTelemetry {
        var w: Int64 = 0
        var h: Int64 = 0
        mpv_get_property(mpv, "width", MPV_FORMAT_INT64, &w)
        mpv_get_property(mpv, "height", MPV_FORMAT_INT64, &h)
        let estFps = mpvGetDouble(mpv, "estimated-vf-fps")
        let containerFps = mpvGetDouble(mpv, "container-fps")
        let rawFps = estFps > 0 ? estFps : (containerFps > 0 ? containerFps : 0)
        let colormatrix = mpvGetString(mpv, "video-params/colormatrix") ?? ""
        let primaries = mpvGetString(mpv, "video-params/primaries") ?? ""
        let gamma = mpvGetString(mpv, "video-params/gamma") ?? ""
        let videoCodec = mpvGetString(mpv, "video-codec") ?? ""
        let videoFormat = mpvGetString(mpv, "video-format") ?? ""
        let maxCll = mpvGetString(mpv, "video-params/max-cll") ?? ""
        let hdrPeak = mpvGetString(mpv, "video-params/hdr-peak") ?? ""
        let audioCodec = mpvGetString(mpv, "audio-codec-name") ?? ""
        let audioCodecDesc = mpvGetString(mpv, "audio-codec") ?? audioCodec
        let audioChannels = Int32(max(0, mpvGetInt64(mpv, "audio-params/channel-count")))
        let audioSampleRate = Int32(max(0, mpvGetInt64(mpv, "audio-params/samplerate")))
        let mediaTitle = mpvGetString(mpv, "media-title") ?? ""
        let aspectVal = Float(mpvGetDouble(mpv, "video-params/aspect"))

        var selectedAudioTitle = ""
        var trackCount: Int64 = 0
        if mpv_get_property(mpv, "track-list/count", MPV_FORMAT_INT64, &trackCount) >= 0 {
            for idx in 0..<Int(trackCount) {
                let typeStr = mpvGetString(mpv, "track-list/\(idx)/type") ?? ""
                if typeStr == "audio" && mpvGetFlag(mpv, "track-list/\(idx)/selected") {
                    selectedAudioTitle = mpvGetString(mpv, "track-list/\(idx)/title") ?? ""
                    break
                }
            }
        }

        let doviMode = currentConfig?.engineConfig.doviProfile7Mode.name ?? ""
        let tel = AppleStreamFormatClassifier.classify(
            colormatrix: colormatrix,
            primaries: primaries,
            gamma: gamma,
            videoCodec: videoCodec,
            videoFormat: videoFormat,
            dynamicHdr10Plus: hdrPeak,
            maxCllHint: maxCll,
            audioCodec: audioCodec,
            audioCodecDesc: audioCodecDesc,
            audioTrackTitle: selectedAudioTitle,
            audioChannels: audioChannels,
            audioSampleRateHz: audioSampleRate,
            mediaTitle: mediaTitle,
            aspectRatio: aspectVal > 0 ? aspectVal : ((w > 0 && h > 0) ? Float(Double(w) / Double(h)) : 0),
            width: Int32(max(0, w)),
            height: Int32(max(0, h)),
            fps: Float(rawFps),
            doviConversionMode: doviMode
        )
        engine?.updateFormatTelemetry(slotId: slotId, tel, bumpRevision: bumpRevision && w > 0 && h > 0)
        return tel
    }

    private func refreshMpvTracks(_ mpv: OpaquePointer) {
        var count: Int64 = 0
        guard mpv_get_property(mpv, "track-list/count", MPV_FORMAT_INT64, &count) >= 0 else { return }
        var audioOpts: [MediaTrackOption] = []
        var subOpts: [MediaTrackOption] = []
        for idx in 0..<Int(count) {
            let typeStr = mpvGetString(mpv, "track-list/\(idx)/type") ?? ""
            let idVal = mpvGetInt64(mpv, "track-list/\(idx)/id")
            let lang = mpvGetString(mpv, "track-list/\(idx)/lang") ?? ""
            let title = mpvGetString(mpv, "track-list/\(idx)/title") ?? ""
            let codec = mpvGetString(mpv, "track-list/\(idx)/codec") ?? ""
            let selected = mpvGetFlag(mpv, "track-list/\(idx)/selected")
            let isDefault = mpvGetFlag(mpv, "track-list/\(idx)/default")
            let label = !title.isEmpty ? title : (!lang.isEmpty ? lang.uppercased() : "Track \(idVal)")
            if typeStr == "audio" {
                audioOpts.append(
                    AppleModelBuilders.shared.makeMediaTrackOption(
                        groupIndex: 0,
                        trackIndex: Int32(audioOpts.count),
                        label: label,
                        language: lang,
                        isSelected: selected,
                        trackType: 1,
                        rawLabel: title,
                        channelCount: 2,
                        mimeType: codec,
                        isDefault: isDefault,
                        trackId: "\(idVal)"
                    )
                )
            } else if typeStr == "sub" {
                subOpts.append(
                    AppleModelBuilders.shared.makeMediaTrackOption(
                        groupIndex: 1,
                        trackIndex: Int32(subOpts.count),
                        label: label,
                        language: lang,
                        isSelected: selected,
                        trackType: 3,
                        rawLabel: title,
                        channelCount: 0,
                        mimeType: codec,
                        isDefault: isDefault,
                        trackId: "\(idVal)"
                    )
                )
            }
        }
        engine?.updateSlotTracks(slotId: slotId, audioTracks: audioOpts, subtitleTracks: subOpts)
    }

    private func mpvGetString(_ mpv: OpaquePointer, _ key: String) -> String? {
        guard let cStr = mpv_get_property_string(mpv, key) else { return nil }
        defer { mpv_free(cStr) }
        return String(cString: cStr)
    }

    private func mpvGetInt64(_ mpv: OpaquePointer, _ key: String) -> Int64 {
        var val: Int64 = 0
        mpv_get_property(mpv, key, MPV_FORMAT_INT64, &val)
        return val
    }

    private func mpvGetDouble(_ mpv: OpaquePointer, _ key: String) -> Double {
        var val: Double = 0
        mpv_get_property(mpv, key, MPV_FORMAT_DOUBLE, &val)
        return val
    }

    private func mpvGetFlag(_ mpv: OpaquePointer, _ key: String) -> Bool {
        var val: Int32 = 0
        mpv_get_property(mpv, key, MPV_FORMAT_FLAG, &val)
        return val != 0
    }
    #endif

    static func extractMpvHttpDiagnostics(from line: String) -> (status: Int32?, retryAfter: String?) {
        var foundStatus: Int32?
        var foundRetryAfter: String?

        let patterns = [
            #"(?:HTTP\s+error|Server\s+returned|status(?:\s+code)?[:=\s]+)\s*(\d{3})\b"#,
            #"\bHTTP/\d(?:\.\d)?\s+(\d{3})\b"#
        ]
        for pattern in patterns {
            if let regex = try? NSRegularExpression(pattern: pattern, options: [.caseInsensitive]),
               let match = regex.firstMatch(in: line, range: NSRange(line.startIndex..., in: line)),
               let range = Range(match.range(at: 1), in: line),
               let code = Int32(line[range]),
               code >= 400 && code <= 599 {
                foundStatus = code
                break
            }
        }

        if let raRegex = try? NSRegularExpression(pattern: #"(?i)retry-after\s*:\s*([^\r\n]+)"#),
           let match = raRegex.firstMatch(in: line, range: NSRange(line.startIndex..., in: line)),
           let range = Range(match.range(at: 1), in: line) {
            let trimmed = line[range].trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty {
                foundRetryAfter = trimmed
            }
        }

        return (foundStatus, foundRetryAfter)
    }

    private static func stripCrlf(_ raw: String) -> String {
        raw.replacingOccurrences(of: "\r", with: "").replacingOccurrences(of: "\n", with: "")
    }

    private func applyDisplayCriteriaAfrIfNeeded(
        fps: Float,
        hdrFormat: String,
        width: Int32 = 1920,
        height: Int32 = 1080
    ) {
        #if os(tvOS)
        guard slotId == 0,
              let cfg = currentConfig,
              cfg.engineConfig.afrMode != .off,
              fps > 1.0 else { return }

        let primaries: CFString
        let transfer: CFString
        let matrix: CFString
        switch hdrFormat {
        case "HLG":
            primaries = kCMFormatDescriptionColorPrimaries_ITU_R_2020
            transfer = kCMFormatDescriptionTransferFunction_ITU_R_2100_HLG
            matrix = kCMFormatDescriptionYCbCrMatrix_ITU_R_2020
        case "HDR10", "Dolby Vision":
            primaries = kCMFormatDescriptionColorPrimaries_ITU_R_2020
            transfer = kCMFormatDescriptionTransferFunction_SMPTE_ST_2084_PQ
            matrix = kCMFormatDescriptionYCbCrMatrix_ITU_R_2020
        default:
            primaries = kCMFormatDescriptionColorPrimaries_ITU_R_709_2
            transfer = kCMFormatDescriptionTransferFunction_ITU_R_709_2
            matrix = kCMFormatDescriptionYCbCrMatrix_ITU_R_709_2
        }

        let extDict: [CFString: Any] = [
            kCMFormatDescriptionExtension_ColorPrimaries: primaries,
            kCMFormatDescriptionExtension_TransferFunction: transfer,
            kCMFormatDescriptionExtension_YCbCrMatrix: matrix,
        ]
        var formatDesc: CMVideoFormatDescription?
        let status = CMVideoFormatDescriptionCreate(
            allocator: kCFAllocatorDefault,
            codecType: kCMVideoCodecType_HEVC,
            width: Int32(max(width, 1920)),
            height: Int32(max(height, 1080)),
            extensions: extDict as CFDictionary,
            formatDescriptionOut: &formatDesc
        )
        guard status == noErr, let desc = formatDesc else { return }

        DispatchQueue.main.async {
            guard let window = UIApplication.shared.connectedScenes
                .compactMap({ $0 as? UIWindowScene })
                .flatMap({ $0.windows })
                .first(where: { $0.isKeyWindow }) else { return }
            window.avDisplayManager.preferredDisplayCriteria = AVDisplayCriteria(
                refreshRate: fps,
                formatDescription: desc
            )
        }
        #else
        _ = (fps, hdrFormat, width, height)
        #endif
    }

    private func clearDisplayCriteriaAfrIfNeeded() {
        #if os(tvOS)
        guard slotId == 0 else { return }
        DispatchQueue.main.async {
            for scene in UIApplication.shared.connectedScenes {
                guard let ws = scene as? UIWindowScene else { continue }
                for window in ws.windows {
                    window.avDisplayManager.preferredDisplayCriteria = nil
                }
            }
        }
        #endif
    }

    private func installRemoteCommandsIfNeeded() {
        #if canImport(MediaPlayer)
        stateLock.lock()
        if remoteCommandsWanted {
            stateLock.unlock()
            return
        }
        remoteCommandsWanted = true
        stateLock.unlock()
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.stateLock.lock()
            let stillWanted = self.remoteCommandsWanted && self.playCommandTarget == nil
            self.stateLock.unlock()
            guard stillWanted else { return }

            let cc = MPRemoteCommandCenter.shared()
            cc.playCommand.isEnabled = true
            let playTarget = cc.playCommand.addTarget { [weak self] _ in
                guard let self else { return .commandFailed }
                self.engine?.notifyExternalPlaybackCommand(slotId: self.slotId, wantPlay: true)
                self.play()
                return .success
            }
            cc.pauseCommand.isEnabled = true
            let pauseTarget = cc.pauseCommand.addTarget { [weak self] _ in
                guard let self else { return .commandFailed }
                self.engine?.notifyExternalPlaybackCommand(slotId: self.slotId, wantPlay: false)
                self.pause()
                return .success
            }
            cc.togglePlayPauseCommand.isEnabled = true
            let toggleTarget = cc.togglePlayPauseCommand.addTarget { [weak self] _ in
                guard let self else { return .commandFailed }
                let currentlyPlaying = self.engine?.slotState(slotId: self.slotId)?.isPlaying ?? false
                self.engine?.notifyExternalPlaybackCommand(slotId: self.slotId, wantPlay: !currentlyPlaying)
                if currentlyPlaying { self.pause() } else { self.play() }
                return .success
            }

            self.stateLock.lock()
            if self.remoteCommandsWanted {
                self.playCommandTarget = playTarget
                self.pauseCommandTarget = pauseTarget
                self.togglePlayPauseCommandTarget = toggleTarget
            } else {
                cc.playCommand.removeTarget(playTarget)
                cc.pauseCommand.removeTarget(pauseTarget)
                cc.togglePlayPauseCommand.removeTarget(toggleTarget)
            }
            self.stateLock.unlock()
        }
        #endif
    }

    private func uninstallRemoteCommands(syncMain: Bool) {
        #if canImport(MediaPlayer)
        stateLock.lock()
        remoteCommandsWanted = false
        let playTarget = playCommandTarget
        let pauseTarget = pauseCommandTarget
        let toggleTarget = togglePlayPauseCommandTarget
        playCommandTarget = nil
        pauseCommandTarget = nil
        togglePlayPauseCommandTarget = nil
        stateLock.unlock()

        guard playTarget != nil || pauseTarget != nil || toggleTarget != nil else { return }
        let removeBlock: () -> Void = {
            let cc = MPRemoteCommandCenter.shared()
            if let playTarget { cc.playCommand.removeTarget(playTarget) }
            if let pauseTarget { cc.pauseCommand.removeTarget(pauseTarget) }
            if let toggleTarget { cc.togglePlayPauseCommand.removeTarget(toggleTarget) }
        }
        if syncMain {
            if Thread.isMainThread {
                removeBlock()
            } else {
                DispatchQueue.main.sync(execute: removeBlock)
            }
        } else {
            DispatchQueue.main.async(execute: removeBlock)
        }
        #endif
    }

    private func updateNowPlayingInfo(isPlaying: Bool) {
        #if canImport(MediaPlayer)
        guard currentConfig?.enableMediaSession == true && currentConfig?.isMultiView != true else { return }
        let title = engine?.slotState(slotId: slotId)?.channelId ?? "Dialbird"
        var info: [String: Any] = [
            MPMediaItemPropertyTitle: title,
            MPNowPlayingInfoPropertyPlaybackRate: isPlaying ? Double(currentSpeed) : 0.0,
            MPNowPlayingInfoPropertyIsLiveStream: currentConfig?.isLive ?? true,
        ]
        if let posMs = currentPositionMs()?.int64Value {
            info[MPNowPlayingInfoPropertyElapsedPlaybackTime] = Double(posMs) / 1000.0
        }
        if let durMs = durationMs()?.int64Value, durMs > 0 {
            info[MPMediaItemPropertyPlaybackDuration] = Double(durMs) / 1000.0
        }
        DispatchQueue.main.async {
            MPNowPlayingInfoCenter.default().nowPlayingInfo = info
        }
        #endif
    }

    private func teardownBackends(syncMain: Bool) {
        stateLock.lock()
        backend = .none
        let routeToRevoke = activeProxyRouteId
        activeProxyRouteId = nil
        let shouldClearMediaSession = (currentConfig?.enableMediaSession == true && currentConfig?.isMultiView != true)
        stateLock.unlock()

        AppleOriginBoundAuthProxy.shared.revokeRoute(routeToRevoke)
        engine?.clearFormatTelemetry(slotId: slotId)

        statusObserver?.invalidate()
        statusObserver = nil
        rateObserver?.invalidate()
        rateObserver = nil
        if let endObserver {
            NotificationCenter.default.removeObserver(endObserver)
            self.endObserver = nil
        }
        if let errorObserver {
            NotificationCenter.default.removeObserver(errorObserver)
            self.errorObserver = nil
        }

        let playerToRelease = avPlayer
        let renderViewToClear = boundRenderView
        avPlayer = nil
        let clearAvOnMain: () -> Void = {
            playerToRelease?.pause()
            playerToRelease?.replaceCurrentItem(with: nil)
            renderViewToClear?.avPlayerLayer.player = nil
            renderViewToClear?.avPlayerLayer.isHidden = true
        }
        if syncMain {
            if Thread.isMainThread {
                clearAvOnMain()
            } else {
                DispatchQueue.main.sync(execute: clearAvOnMain)
            }
            #if !os(tvOS)
            pipController = nil
            #endif
        } else {
            DispatchQueue.main.async(execute: clearAvOnMain)
        }

        // Serialized teardown: waits for in-flight property/command/render accesses and event-loop
        // drain BEFORE freeing any render context and calling `mpv_terminate_destroy`.
        mpvLifecycle.teardown(waitForCompletion: syncMain)
        if boundRenderView === renderViewToClear {
            boundRenderView = nil
        }

        if syncMain {
            clearDisplayCriteriaAfrIfNeeded()
        }
        #if canImport(MediaPlayer)
        if shouldClearMediaSession {
            DispatchQueue.main.async {
                MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
            }
        }
        #endif
    }

    private func configureAudioSessionIfNeeded(isPrimarySlot: Bool) {
        guard isPrimarySlot else { return }
        let session = AVAudioSession.sharedInstance()
        let isHdmi = AppleMpvOptionBuilder.isHdmiRouteActive()
        let options: AVAudioSession.CategoryOptions = []
        try? session.setCategory(.playback, mode: .moviePlayback, policy: isHdmi ? .longFormAudio : .default, options: options)
        try? session.setActive(true)
        if isHdmi {
            let maxChannels = session.maximumOutputNumberOfChannels
            if maxChannels > 2 {
                try? session.setPreferredOutputNumberOfChannels(min(8, maxChannels))
            }
        }
    }

    private static func videoGravity(for mode: VideoAspectMode) -> AVLayerVideoGravity {
        switch mode {
        case .fill: return .resizeAspectFill
        default: return .resizeAspect
        }
    }
}
