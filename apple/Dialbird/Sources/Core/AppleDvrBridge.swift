import Foundation
import DialbirdCore

/// Unified Apple DVR delegate routing recording requests to:
/// 1) Paired Windows Desktop LAN DVR Companion (`:dvr-agent`) for closed-app PC + NAS recording, and/or
/// 2) Direct AMSMB2 NAS deletion, size probes, and streaming loopback playback.
final class AppleDvrBridge: NSObject, AppleDvrDelegate {
    private let companion: LanDvrCompanionClient
    private let smb: AppleSmbClient
    private let smbSecretProvider: () -> SmbDvrConfig?
    private let originLabel: String
    private let providerLock = NSLock()
    private var isCompanionReplayLockedProvider: () -> Bool

    init(
        companion: LanDvrCompanionClient,
        smb: AppleSmbClient = .shared,
        originLabel: String,
        smbSecretProvider: @escaping () -> SmbDvrConfig?,
        isCompanionReplayLockedProvider: @escaping () -> Bool = { false }
    ) {
        self.companion = companion
        self.smb = smb
        self.originLabel = originLabel
        self.smbSecretProvider = smbSecretProvider
        self.isCompanionReplayLockedProvider = isCompanionReplayLockedProvider
        super.init()
    }

    func setCompanionReplayLockedProvider(_ provider: @escaping () -> Bool) {
        providerLock.lock()
        isCompanionReplayLockedProvider = provider
        providerLock.unlock()
    }

    private func isCompanionReplayLocked() -> Bool {
        providerLock.lock()
        let provider = isCompanionReplayLockedProvider
        providerLock.unlock()
        return provider()
    }

    func scheduleRecording(
        item: Recording,
        prePaddingMinutes: Int32,
        postPaddingMinutes: Int32
    ) -> AppleDvrScheduleResult {
        _ = (prePaddingMinutes, postPaddingMinutes)
        return scheduleOnCompanion(item: item, trims: [])
    }

    func scheduleAutoDvrRecording(
        item: Recording,
        prePaddingMinutes: Int32,
        postPaddingMinutes: Int32,
        trims: [ScheduledWindowTrim]
    ) -> AppleDvrScheduleResult {
        _ = (prePaddingMinutes, postPaddingMinutes)
        let trimPayloads = Self.makeTrimPayloads(trims)
        guard trimPayloads.count == trims.count else {
            return AppleResultFactories.shared.dvrScheduleFailed(reason: "Invalid companion recording trim.")
        }
        return scheduleOnCompanion(item: item, trims: trimPayloads)
    }

    private func scheduleOnCompanion(
        item: Recording,
        trims: [CompanionWindowTrimPayload]
    ) -> AppleDvrScheduleResult {
        let resultBox = LockedResultBox<Result<(Recording, [Recording]), Error>>()
        let semaphore = DispatchSemaphore(value: 0)
        let companion = self.companion
        let originLabel = self.originLabel
        Task.detached {
            defer { semaphore.signal() }
            do {
                let remote = try await companion.scheduleRecording(
                    item: item,
                    applyPadding: false,
                    trims: trims,
                    originDevice: originLabel
                )
                let main = Self.makeRecordingFromCompanion(remote, originDevice: originLabel, localItem: item)
                let appliedTrims = (remote.appliedTrims ?? []).map {
                    Self.makeRecordingFromCompanion($0, originDevice: originLabel)
                }
                resultBox.set(.success((main, appliedTrims)))
            } catch {
                resultBox.set(.failure(error))
            }
        }
        // Core invokes this on Dispatchers.IO. The bounded requests, including reconciliation,
        // finish before the caller can persist a result or allow a retry.
        semaphore.wait()
        switch resultBox.get() {
        case .success(let (rec, appliedTrims)):
            return AppleResultFactories.shared.dvrScheduled(recording: rec, appliedTrims: appliedTrims)
        case .failure(let err):
            return AppleResultFactories.shared.dvrScheduleFailed(reason: err.localizedDescription)
        case nil:
            return AppleResultFactories.shared.dvrScheduleFailed(reason: "LAN DVR Companion returned no response.")
        }
    }

    static func makeTrimPayloads(_ trims: [ScheduledWindowTrim]) -> [CompanionWindowTrimPayload] {
        trims.compactMap { trim in
            guard let safeId = sanitizedRecordingId(trim.recordingId),
                  trim.trimStart || trim.trimEnd else {
                return nil
            }
            return CompanionWindowTrimPayload(
                recordingId: safeId,
                startMs: trim.startMs,
                endMs: trim.endMs,
                trimStart: trim.trimStart,
                trimEnd: trim.trimEnd,
                prePaddingMinutes: Int(DvrPaddingPolicy.shared.clampPre(m: trim.prePaddingMinutes)),
                postPaddingMinutes: Int(DvrPaddingPolicy.shared.clampPost(m: trim.postPaddingMinutes))
            )
        }
    }

    private static func makeRecordingFromCompanion(
        _ item: CompanionRecordingItem,
        originDevice: String,
        localItem: Recording? = nil
    ) -> Recording {
        Recording(
            id: item.id,
            channelId: localItem?.channelId ?? item.channelId,
            sourceId: localItem?.sourceId ?? item.sourceId,
            channelTitle: localItem?.channelTitle ?? item.channelTitle,
            groupKey: localItem?.groupKey ?? item.groupKey ?? "",
            feedKey: localItem?.feedKey ?? item.feedKey ?? "",
            title: item.title,
            startMs: item.startMs,
            endMs: item.endMs,
            status: item.status,
            detail: item.detail,
            safDocumentUri: nil,
            prePaddingMinutes: DvrPaddingPolicy.shared.clampPre(m: Int32(clamping: item.prePaddingMinutes ?? Int(localItem?.prePaddingMinutes ?? 0))),
            postPaddingMinutes: DvrPaddingPolicy.shared.clampPost(m: Int32(clamping: item.postPaddingMinutes ?? Int(localItem?.postPaddingMinutes ?? 0))),
            detailCode: nil,
            smbRelativePath: item.smbRelativePath,
            adMarkersJson: nil,
            failoverCount: 0,
            originDevice: localItem?.originDevice ?? originDevice,
            smbTargetId: localItem?.smbTargetId
        )
    }

    static func computeCompanionTrimmedWindow(
        existingStartMs: Int64,
        existingEndMs: Int64,
        existingPrePaddingMinutes: Int32,
        existingPostPaddingMinutes: Int32,
        existingStatus: String,
        trim: ScheduledWindowTrim
    ) -> (startMs: Int64, endMs: Int64, prePaddingMinutes: Int32, postPaddingMinutes: Int32)? {
        guard existingStatus == Recording.Companion.shared.SCHEDULED else {
            return nil
        }
        let effStart = trim.trimStart ? max(existingStartMs, trim.startMs) : existingStartMs
        let effEnd = trim.trimEnd ? min(existingEndMs, trim.endMs) : existingEndMs
        guard effEnd > effStart else {
            return nil
        }
        let effPre = trim.trimStart
            ? DvrPaddingPolicy.shared.clampPre(m: min(existingPrePaddingMinutes, trim.prePaddingMinutes))
            : DvrPaddingPolicy.shared.clampPre(m: existingPrePaddingMinutes)
        let effPost = trim.trimEnd
            ? DvrPaddingPolicy.shared.clampPost(m: min(existingPostPaddingMinutes, trim.postPaddingMinutes))
            : DvrPaddingPolicy.shared.clampPost(m: existingPostPaddingMinutes)
        guard effStart != existingStartMs || effEnd != existingEndMs
            || effPre != existingPrePaddingMinutes || effPost != existingPostPaddingMinutes else {
            return nil
        }
        return (
            startMs: effStart,
            endMs: effEnd,
            prePaddingMinutes: effPre,
            postPaddingMinutes: effPost
        )
    }

    static func computeCompanionTrimmedWindow(
        existingStartMs: Int64,
        existingEndMs: Int64,
        existingStatus: String,
        trim: ScheduledWindowTrim
    ) -> (startMs: Int64, endMs: Int64, prePaddingMinutes: Int32, postPaddingMinutes: Int32)? {
        computeCompanionTrimmedWindow(
            existingStartMs: existingStartMs,
            existingEndMs: existingEndMs,
            existingPrePaddingMinutes: trim.prePaddingMinutes,
            existingPostPaddingMinutes: trim.postPaddingMinutes,
            existingStatus: existingStatus,
            trim: trim
        )
    }

    func stopRecording(recordingId: String) {
        guard companion.currentServer != nil, let safeId = Self.sanitizedRecordingId(recordingId) else { return }
        Task.detached { [weak self] in
            try? await self?.companion.cancelRecording(id: safeId)
        }
    }

    func removeRecording(item: Recording, forceRemoveRowOnly: Bool) -> RecordingRemoveResult {
        if forceRemoveRowOnly {
            return AppleResultFactories.shared.recordingRemoved()
        }
        let isCompanionOrigin = (item.originDevice?.contains("Companion") == true)
        if isCompanionOrigin || companion.currentServer != nil {
            guard companion.currentServer != nil else {
                return AppleResultFactories.shared.recordingStorageDeleteFailed(
                    storage: "Companion",
                    reason: "LAN DVR Companion is not paired."
                )
            }
            if let safeId = Self.sanitizedRecordingId(item.id) {
                let errBox = LockedResultBox<String?>()
                let semaphore = DispatchSemaphore(value: 0)
                Task.detached { [weak self] in
                    guard let self else {
                        errBox.set("DVR bridge unavailable.")
                        semaphore.signal()
                        return
                    }
                    do {
                        try await self.companion.deleteRecording(id: safeId)
                        errBox.set(nil)
                    } catch {
                        errBox.set(error.localizedDescription)
                    }
                    semaphore.signal()
                }
                if semaphore.wait(timeout: .now() + 8) == .timedOut {
                    if isCompanionOrigin {
                        return AppleResultFactories.shared.recordingStorageDeleteFailed(
                            storage: "Companion",
                            reason: "Timed out deleting recording on LAN DVR Companion."
                        )
                    }
                } else if let errMsg = errBox.get() ?? nil, isCompanionOrigin {
                    return AppleResultFactories.shared.recordingStorageDeleteFailed(
                        storage: "Companion",
                        reason: errMsg
                    )
                }
            }
        }
        if let smbRel = item.smbRelativePath, !smbRel.isEmpty {
            guard let cfg = smbSecretProvider(), cfg.isConfigured else {
                return AppleResultFactories.shared.recordingStorageDeleteFailed(
                    storage: "NAS",
                    reason: "SMB NAS storage is not configured."
                )
            }
            let curTarget = SmbRecordingStorage.shared.computeTargetId(config: cfg)
            if let savedTarget = item.smbTargetId, !savedTarget.isEmpty, savedTarget != curTarget {
                return AppleResultFactories.shared.recordingNasMismatch()
            }
            let del = smb.deleteRecordingResult(config: cfg, relativePath: smbRel)
            if let failed = del as? SmbDeleteResult.Failed {
                return AppleResultFactories.shared.recordingStorageDeleteFailed(storage: "NAS", reason: failed.reason)
            }
            _ = SmbSharedDvrIndex.shared.removeRecording(config: cfg, recordingId: item.id, subdirOverride: nil)
        }
        return AppleResultFactories.shared.recordingRemoved()
    }

    func resolvePlaybackUris(item: Recording) -> [String] {
        var uris: [String] = []
        if !isCompanionReplayLocked(),
           let safeId = Self.sanitizedRecordingId(item.id),
           let loop = companion.playbackLoopbackUrl(recordingId: safeId, partIndex: 0) {
            uris.append(loop)
        }
        if let smbRel = item.smbRelativePath, !smbRel.isEmpty,
           let cfg = smbSecretProvider(), cfg.isConfigured,
           let smbUrl = smb.streamingLoopbackUrl(config: cfg, relativePath: smbRel) {
            uris.append(smbUrl)
        }
        return uris
    }

    func isChasePlayReady(item: Recording) -> Bool {
        if !isCompanionReplayLocked(),
           companion.currentServer != nil &&
            (item.status == Recording.Companion.shared.ACTIVE ||
                item.status == Recording.Companion.shared.COMPLETE ||
                item.status == Recording.Companion.shared.PARTIAL) {
            return true
        }
        guard let smbRel = item.smbRelativePath, !smbRel.isEmpty, let cfg = smbSecretProvider(), cfg.isConfigured else {
            return false
        }
        let res = smb.recordingSizeResult(config: cfg, relativePath: smbRel)
        if let found = res as? SmbSizeResult.Found {
            return found.bytes >= Recording.Companion.shared.CHASE_PLAY_MIN_BYTES
        }
        return false
    }

    func testSmbConnection(config: SmbDvrConfig) -> SmbTestResult {
        smb.testConnection(config: config)
    }

    static func sanitizedRecordingId(_ raw: String) -> String? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !trimmed.contains(".."), !trimmed.contains("/"), !trimmed.contains("\\") else {
            return nil
        }
        let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "-_."))
        guard trimmed.unicodeScalars.allSatisfy({ allowed.contains($0) }) else {
            return nil
        }
        return trimmed
    }
}

private final class LockedResultBox<T> {
    private let lock = NSLock()
    private var value: T?

    func set(_ newValue: T) {
        lock.lock()
        value = newValue
        lock.unlock()
    }

    func get() -> T? {
        lock.lock()
        defer { lock.unlock() }
        return value
    }
}
