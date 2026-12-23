import Foundation
import DialbirdCore

/// Unified Apple DVR delegate routing recording requests to:
/// 1) Paired Windows Desktop LAN DVR Companion (`:dvr-agent`) for closed-app PC + NAS recording, and/or
/// 2) Direct AMSMB2 NAS deletion, size probes, and streaming loopback playback.
final class AppleDvrBridge: NSObject, AppleDvrDelegate, @unchecked Sendable {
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
        let resultBox = LockedBox<Result<(Recording, [Recording]), Error>>()
        let semaphore = DispatchSemaphore(value: 0)
        let companion = self.companion
        let originLabel = self.originLabel
        let itemBox = UncheckedSendable(value: item)
        Task.detached {
            defer { semaphore.signal() }
            do {
                let remote = try await companion.scheduleRecording(
                    item: itemBox.value,
                    applyPadding: false,
                    trims: trims,
                    originDevice: originLabel
                )
                let main = Self.makeRecordingFromCompanion(remote, originDevice: originLabel, localItem: itemBox.value)
                let appliedTrims = (remote.appliedTrims ?? []).map {
                    Self.makeRecordingFromCompanion($0, originDevice: originLabel)
                }
                resultBox.set(.success((main, appliedTrims)))
            } catch {
                resultBox.set(.failure(error))
            }
        }
        // Core invokes this on Dispatchers.IO. Wait with a generous bounded ceiling covering
        // both the Companion schedule POST and read-back reconciliation without risking an infinite hang.
        if semaphore.wait(timeout: .now() + 30) == .timedOut {
            return AppleResultFactories.shared.dvrScheduleFailed(
                reason: "Timed out waiting for LAN DVR Companion schedule confirmation.",
                errorCode: nil
            )
        }
        switch resultBox.get() {
        case .success(let (rec, appliedTrims)):
            return AppleResultFactories.shared.dvrScheduled(recording: rec, appliedTrims: appliedTrims)
        case .failure(let err):
            // The companion's machine-readable code lets the shared VM show localized text (D-45); the English
            // server text is only the fallback for older companions and untyped errors.
            let code = (err as NSError).userInfo[LanDvrCompanionClient.errorCodeUserInfoKey] as? String
            return AppleResultFactories.shared.dvrScheduleFailed(reason: err.localizedDescription, errorCode: code)
        case nil:
            return AppleResultFactories.shared.dvrScheduleFailed(reason: "LAN DVR Companion returned no response.", errorCode: nil)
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
            detailCode: item.detailCode,
            smbRelativePath: item.smbRelativePath,
            adMarkersJson: item.adMarkersJson ?? localItem?.adMarkersJson,
            failoverCount: Int32(clamping: item.failoverCount ?? Int(localItem?.failoverCount ?? 0)),
            originDevice: localItem?.originDevice ?? originDevice,
            smbTargetId: localItem?.smbTargetId,
            contentRating: localItem?.contentRating ?? item.contentRating ?? ""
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

    enum ScheduledRemovalAction: Equatable { case cancel, delete, preserve, unconfirmed }

    static func scheduledRemovalAction(id: String, rows: [CompanionRecordingItem]) -> ScheduledRemovalAction {
        // A profile-filtered listing can omit a recording that still exists.
        guard let row = rows.first(where: { $0.id == id }) else { return .unconfirmed }
        switch row.status {
        case Recording.Companion.shared.SCHEDULED, Recording.Companion.shared.ACTIVE: return .cancel
        case Recording.Companion.shared.COMPLETE, Recording.Companion.shared.PARTIAL: return .preserve
        case Recording.Companion.shared.FAILED: return .delete
        default: return .unconfirmed
        }
    }

    func removeRecording(item: Recording, forceRemoveRowOnly: Bool) -> RecordingRemoveResult {
        if forceRemoveRowOnly {
            return AppleResultFactories.shared.recordingRemoved()
        }
        let hasSmbPath = !(item.smbRelativePath?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ?? true)
        let isNasSharedOnly = (item.sourceId == Recording.Companion.shared.NAS_SHARED_SOURCE_ID) && hasSmbPath
        let isExplicitCompanion = (item.originDevice?.localizedCaseInsensitiveContains("Companion") == true)
        // Recordings scheduled from iPhone/iPad/Apple TV store originDevice as the Apple device label
        // ("Apple TV", "iPhone", "iPad"), NOT "Companion". Any non-NAS-shared row (or any row without an
        // SMB path) is managed by the LAN DVR Companion and MUST propagate deletion failures rather than
        // silently deleting only the local DB entry.
        let isCompanionManaged = isExplicitCompanion || !isNasSharedOnly
        if isCompanionManaged || companion.currentServer != nil {
            if isCompanionManaged && companion.currentServer == nil && !hasSmbPath {
                return AppleResultFactories.shared.recordingStorageDeleteFailed(
                    storage: "Companion",
                    reason: "LAN DVR Companion is not paired."
                )
            }
            if let server = companion.currentServer, let safeId = Self.sanitizedRecordingId(item.id) {
                let errBox = LockedBox<Error>()
                let blockedRemoval = LockedBox<String>()
                let semaphore = DispatchSemaphore(value: 0)
                let localWasScheduled = (item.status == Recording.Companion.shared.SCHEDULED)
                let removal = RemoteRemovalDeadline(seconds: 10)
                let worker = Task.detached { [weak self] in
                    defer { semaphore.signal() }
                    guard let self else {
                        errBox.set(NSError(domain: "AppleDvrBridge", code: -1, userInfo: [NSLocalizedDescriptionKey: "DVR bridge unavailable."]))
                        return
                    }
                    do {
                        if localWasScheduled {
                            // H11: Before removing a local row still marked Scheduled, check the Companion's
                            // authoritative status so deleting a stale Scheduled row never destroys a completed recording.
                            try Task.checkCancellation()
                            let lookupBudget = removal.remaining
                            guard lookupBudget >= 0.5 else { throw URLError(.timedOut) }
                            let remoteItems = try await self.companion.fetchRecordings(server: server, resourceTimeout: lookupBudget)
                            switch Self.scheduledRemovalAction(id: safeId, rows: remoteItems) {
                            case .cancel:
                                try await self.companion.removeRecording(id: safeId, server: server, cancelOnly: true, removal: removal)
                            case .delete:
                                try await self.companion.removeRecording(id: safeId, server: server, cancelOnly: false, removal: removal)
                            case .preserve:
                                blockedRemoval.set("Recording already completed on LAN DVR Companion. Refresh before deleting.")
                            case .unconfirmed:
                                blockedRemoval.set("Recording status unavailable. Refresh Companion recordings before deleting.")
                            }
                        } else {
                            try await self.companion.removeRecording(id: safeId, server: server, cancelOnly: false, removal: removal)
                        }
                    } catch {
                        errBox.set(error)
                    }
                }
                if !removal.wait(for: worker, signal: semaphore) {
                    if isCompanionManaged {
                        return AppleResultFactories.shared.recordingStorageDeleteFailed(
                            storage: "Companion",
                            reason: "Timed out deleting recording on LAN DVR Companion."
                        )
                    }
                } else if let reason = blockedRemoval.get() {
                    return AppleResultFactories.shared.recordingStorageDeleteFailed(
                        storage: "Companion",
                        reason: reason
                    )
                } else if isCompanionManaged, let err = errBox.get() {
                    return AppleResultFactories.shared.recordingStorageDeleteFailed(
                        storage: "Companion",
                        reason: err.localizedDescription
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
            // M52: Shared NAS manifest removal runs in Kotlin AppleDvrPlatform.removeRecording so failures queue retry.
        }
        return AppleResultFactories.shared.recordingRemoved()
    }

    func resolvePlaybackUris(item: Recording) -> [String] {
        resolvePlaybackUris(item: item, knownPartCount: nil)
    }

    func resolvePlaybackUris(item: Recording, knownPartCount: Int?) -> [String] {
        var uris: [String] = []
        let smbUrl: String? = {
            guard let smbRel = item.smbRelativePath, !smbRel.isEmpty,
                  let cfg = smbSecretProvider(), cfg.isConfigured else { return nil }
            return smb.streamingLoopbackUrl(config: cfg, relativePath: smbRel)
        }()
        // M134: Prefer direct SMB for NAS-shared recordings when SMB is configured.
        if item.sourceId == Recording.Companion.shared.NAS_SHARED_SOURCE_ID, let smbUrl {
            return [smbUrl]
        }
        if !isCompanionReplayLocked(),
           let safeId = Self.sanitizedRecordingId(item.id),
           companion.currentServer != nil {
            let companionHasPart0: Bool = {
                guard smbUrl != nil else { return true }
                return probeCompanionPart0Exists(recordingId: safeId) == true
            }()
            if companionHasPart0,
               let firstLoop = companion.playbackLoopbackUrl(recordingId: safeId, partIndex: 0) {
                uris.append(firstLoop)
                // H14: prefer explicit Companion partCount when provided; otherwise probe bounded additional parts
                // independently of failoverCount so restarted/resumed multi-part recordings never drop later sessions.
                if let explicitCount = knownPartCount, explicitCount >= 1 {
                    for idx in 1..<min(16, explicitCount) {
                        if let partUrl = companion.playbackLoopbackUrl(recordingId: safeId, partIndex: idx) {
                            uris.append(partUrl)
                        }
                    }
                } else {
                    let expectedExtra = max(0, min(15, Int(item.failoverCount)))
                    let extraParts = resolveAdditionalCompanionPartIndices(recordingId: safeId, expectedExtraParts: expectedExtra)
                    for idx in extraParts {
                        if let partUrl = companion.playbackLoopbackUrl(recordingId: safeId, partIndex: idx) {
                            uris.append(partUrl)
                        }
                    }
                }
                // H14: Companion already streams the leading NAS part at partIndex 0 — do NOT append SMB as a duplicate extra part.
                return uris
            }
        }
        if let smbUrl {
            uris.append(smbUrl)
        }
        return uris
    }

    private func probeCompanionPart0Exists(recordingId: String) -> Bool? {
        let box = LockedBox<Bool>()
        let semaphore = DispatchSemaphore(value: 0)
        let companion = self.companion
        let task = Task.detached(priority: .userInitiated) {
            defer { semaphore.signal() }
            if let exists = await companion.probeRecordingPartExists(id: recordingId, partIndex: 0) {
                box.set(exists)
            }
        }
        if semaphore.wait(timeout: .now() + 2.0) == .timedOut {
            task.cancel()
            return nil
        }
        return box.get()
    }

    static func fallbackAdditionalPartIndices(expectedExtraParts: Int) -> [Int] {
        expectedExtraParts > 0 ? Array(1...expectedExtraParts) : []
    }

    private func resolveAdditionalCompanionPartIndices(recordingId: String, expectedExtraParts: Int) -> [Int] {
        let box = LockedBox<[Int]>()
        let semaphore = DispatchSemaphore(value: 0)
        let companion = self.companion
        let probeTask = Task.detached(priority: .userInitiated) {
            defer { semaphore.signal() }
            var found: [Int] = []
            for idx in 1..<16 {
                if Task.isCancelled { break }
                if let exists = await companion.probeRecordingPartExists(id: recordingId, partIndex: idx) {
                    if exists {
                        found.append(idx)
                        box.set(found)
                    } else {
                        break
                    }
                } else if idx <= expectedExtraParts {
                    // Fallback to recorded failoverCount when HEAD probe fails transiently.
                    found.append(idx)
                } else {
                    break
                }
            }
            box.set(found)
        }
        if semaphore.wait(timeout: .now() + 2.5) == .timedOut {
            probeTask.cancel()
            let confirmed = box.get() ?? []
            return Self.fallbackAdditionalPartIndices(
                expectedExtraParts: max(expectedExtraParts, confirmed.last ?? 0)
            )
        }
        return box.get() ?? Self.fallbackAdditionalPartIndices(expectedExtraParts: expectedExtraParts)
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
