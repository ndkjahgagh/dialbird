import Foundation
import DialbirdCore

extension Notification.Name {
    static let dialbirdFormatTelemetryDidChange = Notification.Name("DialbirdFormatTelemetryDidChange")
}

/// Live stream format & premium badge telemetry captured by `libmpv` or `AVPlayer` for HUD pills,
/// auto-fading stream-lock pop-up badges, and friendly Stats for Nerds labels.
struct AppleFormatBadgeTelemetry: Equatable, Sendable {
    var width: Int32 = 0
    var height: Int32 = 0
    var fps: Float = 0
    var hdrFormat: String = "SDR"
    var dolbyVisionProfile: Int32 = 0
    var hdr10PlusPresent: Bool = false
    var videoCodec: String = ""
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
        let gm = gamma.lowercased()
        let vc = videoCodec.lowercased()
        let vf = videoFormat.lowercased()
        let dyn = "\(dynamicHdr10Plus) \(maxCllHint)".lowercased()

        let isDv = cm.contains("dolbyvision") || cm.contains("dovi") ||
            gm.contains("dolby") || vc.contains("dvhe") || vc.contains("dvh1") ||
            vc.contains("dvav") || vc.contains("dva1") || vc.range(of: #"\bdav1\b"#, options: .regularExpression) != nil ||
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
        } else if gm.contains("hdr10") || gm.contains("pq") || gm.contains("st2084") || gm.contains("smpte2084") {
            hdrFormat = "HDR10"
        } else if gm.contains("hlg") || gm.contains("arib") {
            hdrFormat = "HLG"
        // Wide-gamut primaries alone do not establish an HDR transfer function.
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
            audioCombined.contains("dts-uhd") ||
            audioCombined.range(of: #"\bdts[\s:._-]*x[\s:._-]+p2\b"#, options: .regularExpression) != nil {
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
            hasImaxMetadataFlag: false // The shared formatter performs token-aware title matching.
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
            doviConversionMode: doviConversionMode,
            audioOutput: nil
        )

        return AppleFormatBadgeTelemetry(
            width: width,
            height: height,
            fps: fps,
            hdrFormat: hdrFormat,
            dolbyVisionProfile: dvProfile,
            hdr10PlusPresent: hdr10Plus,
            videoCodec: videoCodec,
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

/// Pure testable planner for Plex SMB (`plexsmb://` / `smb://`) -> HTTP fallback transitions and
/// sanitized outbound HTTP headers.
enum ApplePlexSmbPlaybackPlanner {
    static let fallbackUrlHeaderName = "X-Dialbird-Smb-Fallback-Url"

    struct PrePlaybackPlan: Equatable, Sendable {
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
            externalSubtitles: config.externalSubtitles,
            subtitlesDisabled: config.subtitlesDisabled
        )
    }
}
