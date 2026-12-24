import Foundation
import DialbirdCore

/// Pure testable Dispatcharr auto-refresh scheduler matching `DispatcharrRefreshSchedule.kt` (3.5.4).
/// Schedules bounded polls around `SCHEDULED` start and `RECORDING` end boundaries without
/// keeping a background loop alive indefinitely for stuck/expired records.
enum AppleDispatcharrRefreshSchedule {
    enum BoundaryStatus: Equatable {
        case scheduled
        case recording
        case other
    }

    struct Entry: Equatable {
        let status: BoundaryStatus
        let startEpochSec: Int64
        let endEpochSec: Int64

        init(status: BoundaryStatus, startEpochSec: Int64, endEpochSec: Int64) {
            self.status = status
            self.startEpochSec = startEpochSec
            self.endEpochSec = endEpochSec
        }
    }

    static let staleScheduledPollSeconds: Int64 = 30
    static let openEndedPollSeconds: Int64 = 60

    static func nextRefreshSeconds(entries: [Entry], nowSec: Int64) -> Int64? {
        var best: Int64?
        for row in entries {
            let delay: Int64
            switch row.status {
            case .scheduled:
                if row.startEpochSec > 0 {
                    let until = row.startEpochSec - nowSec
                    if until > 0 {
                        delay = min(until, 3600) + 3
                    } else if until >= -120 {
                        delay = 10
                    } else if until >= -300 {
                        delay = 30
                    } else if row.endEpochSec > 0 && nowSec <= row.endEpochSec + 300 {
                        // Missed start transition (>300s past start): keep bounded 30s cadence until end + 300s.
                        delay = staleScheduledPollSeconds
                    } else {
                        continue
                    }
                } else if row.endEpochSec > 0 && nowSec <= row.endEpochSec + 300 {
                    delay = staleScheduledPollSeconds
                } else {
                    continue
                }
            case .recording:
                if row.endEpochSec <= 0 {
                    delay = openEndedPollSeconds
                } else {
                    let until = row.endEpochSec - nowSec
                    if until > 0 {
                        delay = min(until, 3600) + 3
                    } else if until >= -120 {
                        delay = 10
                    } else if until >= -300 {
                        delay = 30
                    } else {
                        continue
                    }
                }
            case .other:
                continue
            }
            if let currentBest = best {
                best = min(currentBest, delay)
            } else {
                best = delay
            }
        }
        return best
    }

    static func nextRefreshSeconds(
        recordings: [DispatcharrServerRecording],
        nowSec: Int64 = Int64(Date().timeIntervalSince1970)
    ) -> Int64? {
        let entries = recordings.map { rec -> Entry in
            let mapped: BoundaryStatus
            switch rec.status {
            case .scheduled: mapped = .scheduled
            case .recording: mapped = .recording
            default: mapped = .other
            }
            return Entry(
                status: mapped,
                startEpochSec: rec.startEpochSec,
                endEpochSec: rec.endEpochSec
            )
        }
        return nextRefreshSeconds(entries: entries, nowSec: nowSec)
    }
}
