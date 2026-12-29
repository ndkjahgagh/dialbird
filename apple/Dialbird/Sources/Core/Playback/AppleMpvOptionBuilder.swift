import Foundation
import AVFoundation
import CoreMedia
import DialbirdCore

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

    func applyStartupOptions(omitStreamLavfO: Bool, setOption: (String, String) -> Int32) -> Bool {
        // MPVKit 1.1.1 defaults to no certificate checks. Reject a player that
        // cannot enable verification, even when the initial URL is HTTP.
        guard options["tls-verify"] == "yes", setOption("tls-verify", "yes") >= 0 else { return false }
        for (key, value) in options where key != "tls-verify" {
            if omitStreamLavfO && key == "stream-lavf-o" { continue }
            _ = setOption(key, value)
        }
        return true
    }
}

struct AppleCaptionStyle: Equatable {
    let scale: Int
    let background: Int
    let edge: Int
    let textColorArgb: Int32

    init(
        scale: Int,
        background: Int,
        edge: Int,
        textColorArgb: Int32 = Int32(bitPattern: 0xFFFFFFFF)
    ) {
        self.scale = scale
        self.background = background
        self.edge = edge
        self.textColorArgb = textColorArgb
    }

    func textStyleRule() -> AVTextStyleRule? {
        let opacity = Double(min(100, max(0, background))) / 100
        let argb = UInt32(bitPattern: textColorArgb)
        let a = Double((argb >> 24) & 0xFF) / 255.0
        let r = Double((argb >> 16) & 0xFF) / 255.0
        let g = Double((argb >> 8) & 0xFF) / 255.0
        let b = Double(argb & 0xFF) / 255.0
        let edgeStyle: CFString
        switch edge {
        case 1: edgeStyle = kCMTextMarkupCharacterEdgeStyle_Uniform
        case 2: edgeStyle = kCMTextMarkupCharacterEdgeStyle_DropShadow
        default: edgeStyle = kCMTextMarkupCharacterEdgeStyle_None
        }
        return AVTextStyleRule(textMarkupAttributes: [
            kCMTextMarkupAttribute_RelativeFontSize as String: min(200, max(50, scale)),
            kCMTextMarkupAttribute_ForegroundColorARGB as String: [a, r, g, b],
            kCMTextMarkupAttribute_BackgroundColorARGB as String: [opacity, 0.0, 0.0, 0.0],
            kCMTextMarkupAttribute_CharacterEdgeStyle as String: edgeStyle
        ])
    }
}

enum AppleMpvOptionBuilder {
    static func mpvHttpHeaders(from headers: [String: String]) -> (userAgent: String, headerFields: [String]) {
        let stripCrlf: (String) -> String = { raw in
            raw.replacingOccurrences(of: "\r", with: "").replacingOccurrences(of: "\n", with: "")
        }
        let headerFields = headers
            .filter { $0.key.lowercased() != "user-agent" }
            .sorted { $0.key.localizedCaseInsensitiveCompare($1.key) == .orderedAscending }
            .map { "\(stripCrlf($0.key)): \(stripCrlf($0.value))" }
        let userAgent = headers
            .first { $0.key.caseInsensitiveCompare("User-Agent") == .orderedSame }
            .map { stripCrlf($0.value) } ?? ""
        return (userAgent: userAgent, headerFields: headerFields)
    }

    static func mpvSubColorString(textColorArgb: Int32) -> String {
        let argb = UInt32(bitPattern: textColorArgb)
        return String(format: "#%08X", argb)
    }

    static func captionOptions(
        scale: Int,
        background: Int,
        edge: Int,
        textColorArgb: Int32 = Int32(bitPattern: 0xFFFFFFFF)
    ) -> [String: String] {
        // mpv expects #AARRGGBB. In outline mode the same color paints the shadow.
        let boxAlpha = (min(100, max(0, background)) * 255 + 50) / 100
        let alpha = boxAlpha == 0 && edge == 2 ? 255 : boxAlpha
        return [
            "sub-scale": String(Double(min(200, max(50, scale))) / 100),
            "sub-color": mpvSubColorString(textColorArgb: textColorArgb),
            "sub-back-color": String(format: "#%02X000000", alpha),
            "sub-border-style": boxAlpha > 0 ? "background-box" : "outline-and-shadow",
            "sub-border-size": edge == 1 ? "2" : "0",
            "sub-shadow-offset": edge == 2 ? "2" : "0"
        ]
    }
    static func audioChannelsOption(engineConfig: PlayerEngineConfig, isHdmiOutput: Bool) -> String {
        if engineConfig.stereoDownmix {
            return "stereo"
        }
        if !isHdmiOutput {
            return "auto-safe"
        }
        // Apple AVFoundation decodes on-device to LPCM (no raw HDMI bitstream passthrough), so
        // both `.auto` and `.softwarePcm` output multichannel LPCM on HDMI and `auto-safe` elsewhere.
        return "7.1,5.1,stereo"
    }

    static func audioDownmixOption(engineConfig: PlayerEngineConfig) -> String {
        engineConfig.stereoDownmix ? "yes" : "no"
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

        let channelsOpt = audioChannelsOption(engineConfig: engineConfig, isHdmiOutput: isHdmiOutput)
        var opts: [String: String] = [
            "vo": "gpu-next",
            "deinterlace": "auto",
            "gpu-api": "vulkan",
            "gpu-context": "moltenvk",
            "hwdec": effectiveSoftware ? "no" : "videotoolbox",
            // H30: Match Android/Desktop keep-open=no + idle=yes so END_FILE(EOF) triggers live reconnect & auto-advance.
            "keep-open": "no",
            "idle": "yes",
            "tls-verify": "yes",
            "volume-max": "200",
            "sub-ass": engineConfig.useLibassForAss ? "yes" : "no",
            "sub-ass-override": "no",
            "sub-use-margins": subUseMargins ? "yes" : "no",
            "image-subs-video-resolution": "yes",
            "ad-lavc-downmix": audioDownmixOption(engineConfig: engineConfig),
            "demuxer-mkv-probe-start-time": "no",
            "demuxer-lavf-analyzeduration": "1.2",
            "demuxer-lavf-probesize": "1048576",
            "network-timeout": "15",
            "cache": "yes",
            "demuxer-max-bytes": "\(maxBytes)",
            "demuxer-readahead-secs": "\(baseReadAhead)",
            "cache-secs": "\(cacheSecs)",
            "audio-channels": channelsOpt,
            // Decode DTS:X / DTS-HD / TrueHD on-device via FFmpeg -> 7.1 LPCM on Apple (never trigger PMS 7.1 DTS:X -> 5.1 FLAC).
            "audio-spdif": "",
            "target-colorspace-hint": "yes",
            "load-unsafe-playlists": "no",
            "input-default-bindings": "no",
        ]

        if engineConfig.abrPolicy == .forceMax {
            opts["hls-bitrate"] = "max"
        }

        if isMultiView || backBytes > 0 || timeshiftSec > 0 {
            let limit = (isMultiView ? 16 : 64) * 1024 * 1024
            let clampedBack = min(limit, max(backBytes, 16 * 1024 * 1024))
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
