import Foundation
import DialbirdCore

/// Per-open stage latency tracker bridged to `TuneTimingBreakdown` (Live Dispatcharr).
/// Records only genuinely observed stages without backfilling earlier unobserved timestamps.
enum AppleTuneTimingStage: Sendable {
    case responseHeaders
    case firstPacket
    case firstKeyframe
    case firstDecodedFrame
    case firstRenderedFrame
}

struct AppleTuneTimingState: Equatable, Sendable {
    let requestStartMs: Int64
    var responseHeadersMs: Int64? = nil
    var firstPacketMs: Int64? = nil
    var firstKeyframeMs: Int64? = nil
    var firstDecodedFrameMs: Int64? = nil
    var firstRenderedFrameMs: Int64? = nil

    /// Monotonic uptime timestamp in milliseconds (immune to NTP wall-clock backward jumps).
    static func nowEpochMs() -> Int64 {
        max(1, Int64(ProcessInfo.processInfo.systemUptime * 1000.0))
    }

    mutating func mark(_ stage: AppleTuneTimingStage, nowMs: Int64 = nowEpochMs()) {
        let ts = max(requestStartMs, nowMs)
        switch stage {
        case .responseHeaders:
            if responseHeadersMs == nil { responseHeadersMs = ts }
        case .firstPacket:
            if firstPacketMs == nil { firstPacketMs = ts }
        case .firstKeyframe:
            if firstKeyframeMs == nil { firstKeyframeMs = ts }
        case .firstDecodedFrame:
            if firstDecodedFrameMs == nil { firstDecodedFrameMs = ts }
        case .firstRenderedFrame:
            if firstRenderedFrameMs == nil { firstRenderedFrameMs = ts }
        }
    }

    func toKotlin() -> TuneTimingBreakdown {
        TuneTimingBreakdown(
            requestStartMs: requestStartMs,
            responseHeadersMs: responseHeadersMs.map { KotlinLong(value: $0) },
            firstPacketMs: firstPacketMs.map { KotlinLong(value: $0) },
            firstKeyframeMs: firstKeyframeMs.map { KotlinLong(value: $0) },
            firstDecodedFrameMs: firstDecodedFrameMs.map { KotlinLong(value: $0) },
            firstRenderedFrameMs: firstRenderedFrameMs.map { KotlinLong(value: $0) }
        )
    }
}
