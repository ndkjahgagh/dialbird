import Foundation
import AVFoundation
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
