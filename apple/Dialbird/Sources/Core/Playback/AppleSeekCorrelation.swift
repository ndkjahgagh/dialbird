import Foundation

/// Generation- and sequence-scoped tracker separating backend-confirmed presentation position from
/// in-flight seek targets so optimistic seeks never leak into persistence or remote progress (P06).
///
/// Correlation guarantees (`C-H12`, `LOW-5`):
/// - Prior un-restarted MPV seeks are counted in `priorRestartsExpected` so Seek A's delayed
///   `MPV_EVENT_PLAYBACK_RESTART` cannot falsely confirm Seek B.
/// - A `PLAYBACK_RESTART` arriving before `COMMAND_REPLY` sets `restartObserved = true` so the seek
///   still confirms immediately once `COMMAND_REPLY` succeeds (no permanent `time-pos` freeze).
/// - Bounded coalescence/missing-restart fallbacks prevent permanent stalls if libmpv coalesces
///   or drops a restart event for a rapid seek burst.
/// - Sequence correlation uses strict equality (`==`) rather than ordered comparison (`>` / `>=`)
///   so wrapping `nextSequence` past `UInt64.max >> 1` cannot invert correlation.
struct AppleSeekPositionTracker: Equatable, Sendable {
    struct PendingSeek: Equatable, Sendable {
        let generation: UInt64
        let sequence: UInt64
        let targetMs: Int64
        var commandCompleted: Bool = false
        var commandSucceeded: Bool = false
        var restartObserved: Bool = false
        var commandCompletedAtUptimeSec: TimeInterval? = nil
        var priorRestartConsumedAtUptimeSec: TimeInterval? = nil
    }

    private static let maxSequenceValue: UInt64 = (UInt64.max >> 1)
    private static let maxPriorRestartsTracked: Int = 4
    static let coalesceFallbackSec: TimeInterval = 1.0
    static let missingRestartFallbackSec: TimeInterval = 2.5

    private(set) var generation: UInt64 = 0
    private(set) var nextSequence: UInt64 = 0
    private(set) var confirmedMs: Int64? = nil
    private(set) var pendingSeek: PendingSeek? = nil
    private(set) var priorRestartsExpected: Int = 0

    mutating func reset(generation newGeneration: UInt64) {
        generation = newGeneration
        confirmedMs = nil
        pendingSeek = nil
        // Restarts from a previous stream cannot consume the new stream's first seek.
        priorRestartsExpected = 0
    }

    @discardableResult
    mutating func beginSeek(generation gen: UInt64, targetMs: Int64) -> UInt64? {
        guard gen == generation else { return nil }
        if let previous = pendingSeek,
           !previous.restartObserved && (!previous.commandCompleted || previous.commandSucceeded) {
            priorRestartsExpected = min(Self.maxPriorRestartsTracked, priorRestartsExpected + 1)
        }
        if nextSequence >= Self.maxSequenceValue {
            nextSequence = 1
        } else {
            nextSequence &+= 1
            if nextSequence == 0 { nextSequence = 1 }
        }
        pendingSeek = PendingSeek(generation: gen, sequence: nextSequence, targetMs: max(0, targetMs))
        return nextSequence
    }

    mutating func markSeekCommandCompleted(
        generation gen: UInt64,
        sequence: UInt64,
        succeeded: Bool,
        nowUptimeSec: TimeInterval = ProcessInfo.processInfo.systemUptime
    ) {
        guard gen == generation, sequence > 0 else { return }
        guard var active = pendingSeek else { return }
        if active.sequence != sequence {
            // Stale reply for an earlier superseded seek: a failed seek will not emit PLAYBACK_RESTART.
            if !succeeded && priorRestartsExpected > 0 {
                priorRestartsExpected -= 1
            }
            return
        }
        active.commandCompleted = true
        active.commandSucceeded = succeeded
        active.commandCompletedAtUptimeSec = nowUptimeSec
        if !succeeded {
            // Rejected/aborted seek clears pending without promoting targetMs into confirmedMs,
            // while preserving any prior un-restarted seek count (`priorRestartsExpected`).
            pendingSeek = nil
        } else {
            pendingSeek = active
        }
    }

    mutating func markPlaybackRestartObserved(
        generation gen: UInt64,
        nowUptimeSec: TimeInterval = ProcessInfo.processInfo.systemUptime
    ) {
        guard gen == generation else { return }
        guard var active = pendingSeek else {
            if priorRestartsExpected > 0 {
                priorRestartsExpected -= 1
            }
            return
        }
        if priorRestartsExpected > 0 {
            priorRestartsExpected -= 1
            active.priorRestartConsumedAtUptimeSec = nowUptimeSec
            pendingSeek = active
            return
        }
        active.restartObserved = true
        pendingSeek = active
    }

    func canConfirmPendingSeekFromTimePos(
        generation gen: UInt64,
        nowUptimeSec: TimeInterval = ProcessInfo.processInfo.systemUptime
    ) -> Bool {
        guard gen == generation, let active = pendingSeek, active.generation == gen else { return false }
        guard active.commandSucceeded else { return false }
        if active.restartObserved {
            return true
        }
        if priorRestartsExpected == 0,
           let consumedAt = active.priorRestartConsumedAtUptimeSec,
           (nowUptimeSec - consumedAt) >= Self.coalesceFallbackSec {
            return true
        }
        if let completedAt = active.commandCompletedAtUptimeSec,
           (nowUptimeSec - completedAt) >= Self.missingRestartFallbackSec {
            return true
        }
        return false
    }

    @discardableResult
    mutating func confirmSeek(
        generation gen: UInt64,
        sequence: UInt64?,
        confirmedPositionMs: Int64?,
        requireCompletedCommand: Bool = false,
        nowUptimeSec: TimeInterval = ProcessInfo.processInfo.systemUptime
    ) -> Int64? {
        guard gen == generation, let active = pendingSeek else { return nil }
        if let sequence, active.sequence != sequence {
            return nil
        }
        if requireCompletedCommand {
            guard canConfirmPendingSeekFromTimePos(generation: gen, nowUptimeSec: nowUptimeSec) else { return nil }
        }
        // P06: Never promote pendingSeek.targetMs into confirmedMs when confirmedPositionMs is nil or invalid.
        guard let confirmedPositionMs, confirmedPositionMs >= 0 else {
            return nil
        }
        pendingSeek = nil
        priorRestartsExpected = 0
        confirmedMs = confirmedPositionMs
        return confirmedPositionMs
    }

    mutating func cancelSeek(generation gen: UInt64, sequence: UInt64? = nil) {
        guard gen == generation else { return }
        if let sequence {
            guard let active = pendingSeek else { return }
            if active.sequence != sequence {
                if priorRestartsExpected > 0 {
                    priorRestartsExpected -= 1
                }
                return
            }
        }
        // Earlier, superseded seeks can still deliver a restart in this generation.
        pendingSeek = nil
    }

    mutating func observeConfirmedTime(_ ms: Int64, generation gen: UInt64) {
        guard gen == generation, ms >= 0 else { return }
        // Ignore pre-seek stale clock ticks while a seek is awaiting backend confirmation.
        guard pendingSeek == nil else { return }
        confirmedMs = ms
    }

    func confirmedPositionMs(for gen: UInt64) -> Int64? {
        generation == gen ? confirmedMs : nil
    }

    func pendingSeekPositionMs(for gen: UInt64) -> Int64? {
        guard generation == gen, let pending = pendingSeek, pending.generation == gen else { return nil }
        return pending.targetMs
    }

    func effectivePositionMs(for gen: UInt64) -> Int64? {
        pendingSeekPositionMs(for: gen) ?? confirmedPositionMs(for: gen)
    }
}
