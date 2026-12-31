import Foundation
import DialbirdCore

/// Unified Apple DVR delegate routing recording requests to:
/// 1) Paired Windows Desktop LAN DVR Companion (`:dvr-agent`) for closed-app PC + NAS recording, and/or
/// 2) Direct AMSMB2 NAS deletion, size probes, and streaming loopback playback.
final class AppleDvrBridge: NSObject, AppleDvrDelegate, @unchecked Sendable {
    // The Companion can resolve a stable feed to another channel ID. Keep the pinned
    // server's receipt separate from the Apple-local ID used for guide and parental checks.
    struct Receipt: Codable, Equatable, Sendable {
        let recordingId: String
        let fingerprint: String
        let channelId: String
        let sourceId: String

        init(_ row: CompanionRecordingItem, server: CompanionServerRecord) {
            recordingId = row.id
            fingerprint = server.serverFingerprint.lowercased()
            channelId = row.channelId
            sourceId = row.sourceId
        }

        func belongs(to server: CompanionServerRecord) -> Bool {
            !fingerprint.isEmpty && fingerprint == server.serverFingerprint.lowercased()
        }
    }

    private static let receiptKeyPrefix = "dialbird.dvr.receipt.v1."
    private static func receiptKey(_ id: String) -> String { receiptKeyPrefix + id }

    private static func remember(_ receipt: Receipt) throws {
        let data = try JSONEncoder().encode(receipt)
        UserDefaults.standard.set(data, forKey: receiptKey(receipt.recordingId))
    }

    /// Removes orphaned `dialbird.dvr.receipt.v1.<id>` entries whose recording IDs are no longer
    /// present on the Companion server or in local Room storage.
    static func pruneOrphanedReceipts(
        retainingIds: Set<String>,
        defaults: UserDefaults = .standard
    ) {
        let keys = defaults.dictionaryRepresentation().keys
        for key in keys where key.hasPrefix(receiptKeyPrefix) {
            let recId = String(key.dropFirst(receiptKeyPrefix.count))
            if !retainingIds.contains(recId) {
                defaults.removeObject(forKey: key)
            }
        }
    }

    static func authorizedOwner(
        _ row: CompanionRecordingItem, server: CompanionServerRecord, receipt: Receipt?,
        recordingId: String, localChannel: String, localPath: String?
    ) -> Bool {
        guard row.id == recordingId, localPath == nil || row.smbRelativePath == localPath else { return false }
        if let receipt {
            return receipt.belongs(to: server) && receipt == Receipt(row, server: server)
        }
        // A legacy row without a receipt cannot authorize a channel remap.
        return !localChannel.isEmpty && row.channelId == localChannel
    }

    private static func receipt(for id: String) -> Receipt? {
        guard let data = UserDefaults.standard.data(forKey: receiptKey(id)) else { return nil }
        return try? JSONDecoder().decode(Receipt.self, from: data)
    }

    private func pairedOwner(of id: String) -> CompanionServerRecord? {
        guard let server = companion.currentServer else { return nil }
        if UserDefaults.standard.object(forKey: Self.receiptKey(id)) != nil {
            guard let receipt = Self.receipt(for: id),
                  receipt.recordingId == id, receipt.belongs(to: server) else { return nil }
        }
        return server
    }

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
        guard let server = companion.currentServer, !server.serverFingerprint.isEmpty else {
            return AppleResultFactories.shared.dvrScheduleFailed(reason: "Pair a LAN DVR Companion before scheduling.")
        }
        final class ScheduleCommitGate: @unchecked Sendable {
            private let lock = NSLock()
            private var timedOut = false

            func markTimedOut() {
                lock.lock()
                timedOut = true
                lock.unlock()
            }

            func commitIfActive(_ body: () throws -> Void) throws -> Bool {
                lock.lock()
                defer { lock.unlock() }
                guard !timedOut else { return false }
                try body()
                return true
            }
        }
        let resultBox = LockedBox<Result<(Recording, [Recording]), Error>>()
        let commitGate = ScheduleCommitGate()
        let semaphore = DispatchSemaphore(value: 0)
        let companion = self.companion
        let originLabel = self.originLabel
        let itemBox = UncheckedSendable(value: item)
        let scheduleTask = Task.detached {
            defer { semaphore.signal() }
            do {
                try Task.checkCancellation()
                let remote = try await companion.scheduleRecording(
                    item: itemBox.value,
                    applyPadding: false,
                    trims: trims,
                    originDevice: originLabel,
                    server: server
                )
                try Task.checkCancellation()
                guard companion.currentServer == server else { throw URLError(.cancelled) }
                let committed = try commitGate.commitIfActive {
                    try Self.remember(Receipt(remote, server: server))
                }
                guard committed else { throw URLError(.cancelled) }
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
            commitGate.markTimedOut()
            scheduleTask.cancel()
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

    private static func nonBlank(_ value: String?) -> String? {
        guard let v = value, !v.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        return v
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
            groupKey: nonBlank(localItem?.groupKey) ?? item.groupKey ?? "",
            feedKey: nonBlank(localItem?.feedKey) ?? item.feedKey ?? "",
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
            smbTargetId: localItem?.smbRelativePath == item.smbRelativePath ? localItem?.smbTargetId : nil,
            contentRating: nonBlank(localItem?.contentRating) ?? item.contentRating ?? "",
            autoRuleId: localItem?.autoRuleId,
            userOverridden: localItem?.userOverridden ?? false,
            programUid: localItem?.programUid ?? "",
            alarmRevision: localItem?.alarmRevision ?? 0,
            appliedAlarmRevision: localItem?.appliedAlarmRevision ?? 0
        )
    }

    func stopRecording(recordingId: String) {
        guard let safeId = Self.sanitizedRecordingId(recordingId), let server = pairedOwner(of: safeId) else { return }
        Task.detached { [weak self] in
            try? await self?.companion.cancelRecording(id: safeId, expectedServer: server)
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

    static func ownsNasFile(savedTarget: String?, currentTarget: String?) -> Bool {
        guard let saved = nonBlank(savedTarget), let current = nonBlank(currentTarget) else { return false }
        return saved == current
    }
    func removeRecording(item: Recording, forceRemoveRowOnly: Bool) -> RecordingRemoveResult {
        if forceRemoveRowOnly {
            UserDefaults.standard.removeObject(forKey: Self.receiptKey(item.id))
            return AppleResultFactories.shared.recordingRemoved()
        }
        let hasSmbPath = !(item.smbRelativePath?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ?? true)
        let isNasShared = (item.sourceId == Recording.Companion.shared.NAS_SHARED_SOURCE_ID)
        let isNasSharedOnly = isNasShared && hasSmbPath
        let isExplicitCompanion = !isNasShared && (item.originDevice?.localizedCaseInsensitiveContains("Companion") == true)
        // Recordings scheduled from iPhone/iPad/Apple TV store originDevice as the Apple device label
        // ("Apple TV", "iPhone", "iPad"), NOT "Companion". Any non-NAS-shared row (or any row without an
        // SMB path) is managed by the LAN DVR Companion and MUST propagate deletion failures rather than
        // silently deleting only the local DB entry.
        let isCompanionManaged = isExplicitCompanion || !isNasSharedOnly
        if isCompanionManaged {
            guard let safeId = Self.sanitizedRecordingId(item.id), let server = pairedOwner(of: safeId) else {
                return AppleResultFactories.shared.recordingStorageDeleteFailed(
                    storage: "Companion",
                    reason: "A paired LAN DVR Companion and a valid recording ID are required."
                )
            }
            let errBox = LockedBox<Error>()
            let blockedRemoval = LockedBox<String>()
            let semaphore = DispatchSemaphore(value: 0)
            let localWasScheduled = (item.status == Recording.Companion.shared.SCHEDULED)
            let expectedChannel = item.channelId
            let expectedPath = Self.nonBlank(item.smbRelativePath)
            let removal = RemoteRemovalDeadline(seconds: 10)
            let worker = Task.detached { [weak self] in
                defer { semaphore.signal() }
                guard let self else {
                    errBox.set(NSError(domain: "AppleDvrBridge", code: -1, userInfo: [NSLocalizedDescriptionKey: "DVR bridge unavailable."]))
                    return
                }
                do {
                try Task.checkCancellation()
                let lookupBudget = removal.remaining
                guard lookupBudget >= 0.5 else { throw URLError(.timedOut) }
                let remoteItems = try await self.companion.fetchRecordings(server: server, resourceTimeout: lookupBudget)
                let owners = remoteItems.filter { $0.id == safeId }
                guard self.companion.currentServer == server, owners.count == 1, let owner = owners.first,
                      Self.authorizedOwner(
                          owner, server: server, receipt: Self.receipt(for: safeId),
                          recordingId: safeId, localChannel: expectedChannel, localPath: expectedPath
                      ) else {
                    blockedRemoval.set("Refresh Companion recordings before deleting.")
                    return
                }
                if localWasScheduled {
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
                return AppleResultFactories.shared.recordingStorageDeleteFailed(
                    storage: "Companion",
                    reason: "Timed out deleting recording on LAN DVR Companion."
                )
            } else if let reason = blockedRemoval.get() {
                return AppleResultFactories.shared.recordingStorageDeleteFailed(
                    storage: "Companion",
                    reason: reason
                )
            } else if let err = errBox.get() {
                return AppleResultFactories.shared.recordingStorageDeleteFailed(
                    storage: "Companion",
                    reason: err.localizedDescription
                )
            }
            UserDefaults.standard.removeObject(forKey: Self.receiptKey(safeId))
            return AppleResultFactories.shared.recordingRemoved()
        }
        if let smbRel = item.smbRelativePath, !smbRel.isEmpty {
            guard let cfg = smbSecretProvider(), cfg.isConfigured else {
                return AppleResultFactories.shared.recordingStorageDeleteFailed(
                    storage: "NAS",
                    reason: "SMB NAS storage is not configured."
                )
            }
            let curTarget = SmbRecordingStorage.shared.computeTargetId(config: cfg)
            guard Self.ownsNasFile(savedTarget: item.smbTargetId, currentTarget: curTarget) else {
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

    /// D04: Distinguish transient NAS/Companion outages (HTTP 502/503/timeout -> preserve part 0 index)
    /// from confirmed absence (HTTP 404 -> allow fallback to direct SMB when available).
    static func shouldUseCompanionPart0(
        part0Probe: CompanionPartProbeResult,
        hasDirectSmb: Bool
    ) -> Bool {
        switch part0Probe {
        case .available:
            return true
        case .transientUnavailable:
            return true
        case .notFound:
            return !hasDirectSmb
        }
    }

    func resolvePlaybackUris(item: Recording, knownPartCount: Int?) -> [String] {
        resolvePlaybackUris(item: item, knownPartCount: knownPartCount, companionItem: nil)
    }

    func resolvePlaybackUris(
        item: Recording,
        knownPartCount: Int? = nil,
        companionItem: CompanionRecordingItem?
    ) -> [String] {
        var uris: [String] = []
        let smbUrl: String? = {
            guard let smbRel = item.smbRelativePath, !smbRel.isEmpty,
                  let cfg = smbSecretProvider(), cfg.isConfigured,
                  Self.ownsNasFile(savedTarget: item.smbTargetId,
                                   currentTarget: SmbRecordingStorage.shared.computeTargetId(config: cfg)) else { return nil }
            return smb.streamingLoopbackUrl(config: cfg, relativePath: smbRel)
        }()
        // M134: Prefer direct SMB for NAS-shared recordings when SMB is configured.
        if item.sourceId == Recording.Companion.shared.NAS_SHARED_SOURCE_ID {
            return smbUrl.map { [$0] } ?? []
        }
        if !isCompanionReplayLocked(),
           let safeId = Self.sanitizedRecordingId(item.id),
           let server = pairedOwner(of: safeId) {
            // D04: When authoritative Companion segment metadata is available, address every part
            // by immutable segmentId + manifestRevision without ever shifting part 1 into part 0.
            if let comp = companionItem, let segments = comp.segments, !segments.isEmpty {
                let parts = LanDvrCompanionClient.buildPlaybackParts(for: comp) { partIdx, segId, rev in
                    self.companion.playbackLoopbackUrl(
                        recordingId: safeId,
                        partIndex: partIdx,
                        segmentId: segId,
                        manifestRevision: rev,
                        expectedServer: server
                    )
                }
                let urls = parts.compactMap(\.streamUrl)
                if !urls.isEmpty {
                    return urls
                }
            }
            let part0Probe: CompanionPartProbeResult = {
                guard smbUrl != nil else { return .available }
                return probeCompanionPart0Status(recordingId: safeId, expectedServer: server)
            }()
            let companionHasPart0 = Self.shouldUseCompanionPart0(
                part0Probe: part0Probe,
                hasDirectSmb: smbUrl != nil
            )
            if companionHasPart0,
               let firstLoop = companion.playbackLoopbackUrl(
                   recordingId: safeId,
                   partIndex: 0,
                   manifestRevision: companionItem?.manifestRevision,
                   expectedServer: server
               ) {
                uris.append(firstLoop)
                // H14: prefer explicit Companion partCount when provided; otherwise probe bounded additional parts
                // independently of failoverCount so restarted/resumed multi-part recordings never drop later sessions.
                let effectiveCount = knownPartCount ?? companionItem?.partCount
                if let explicitCount = effectiveCount, explicitCount >= 1 {
                    for idx in 1..<min(16, explicitCount) {
                        if let partUrl = companion.playbackLoopbackUrl(
                            recordingId: safeId,
                            partIndex: idx,
                            manifestRevision: companionItem?.manifestRevision,
                            expectedServer: server
                        ) {
                            uris.append(partUrl)
                        }
                    }
                } else {
                    let expectedExtra = max(0, min(15, Int(item.failoverCount)))
                    let extraParts = resolveAdditionalCompanionPartIndices(
                        recordingId: safeId,
                        expectedExtraParts: expectedExtra,
                        expectedServer: server
                    )
                    for idx in extraParts {
                        if let partUrl = companion.playbackLoopbackUrl(recordingId: safeId, partIndex: idx, expectedServer: server) {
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

    private func probeCompanionPart0Status(
        recordingId: String,
        expectedServer: CompanionServerRecord
    ) -> CompanionPartProbeResult {
        let box = LockedBox<CompanionPartProbeResult>()
        let semaphore = DispatchSemaphore(value: 0)
        let companion = self.companion
        let task = Task.detached(priority: .userInitiated) {
            defer { semaphore.signal() }
            let status = await companion.probeRecordingPartStatus(
                id: recordingId,
                partIndex: 0,
                expectedServer: expectedServer
            )
            box.set(status)
        }
        if semaphore.wait(timeout: .now() + 2.0) == .timedOut {
            task.cancel()
            return .transientUnavailable(httpStatus: nil)
        }
        return box.get() ?? .transientUnavailable(httpStatus: nil)
    }

    static func fallbackAdditionalPartIndices(expectedExtraParts: Int) -> [Int] {
        expectedExtraParts > 0 ? Array(1...expectedExtraParts) : []
    }

    private func resolveAdditionalCompanionPartIndices(
        recordingId: String,
        expectedExtraParts: Int,
        expectedServer: CompanionServerRecord
    ) -> [Int] {
        let box = LockedBox<[Int]>()
        let semaphore = DispatchSemaphore(value: 0)
        let companion = self.companion
        let probeTask = Task.detached(priority: .userInitiated) {
            defer { semaphore.signal() }
            var found: [Int] = []
            for idx in 1..<16 {
                if Task.isCancelled { break }
                if let exists = await companion.probeRecordingPartExists(
                    id: recordingId,
                    partIndex: idx,
                    expectedServer: expectedServer
                ) {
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
        if item.sourceId != Recording.Companion.shared.NAS_SHARED_SOURCE_ID,
           !isCompanionReplayLocked(),
           let safeId = Self.sanitizedRecordingId(item.id),
           pairedOwner(of: safeId) != nil &&
            (item.status == Recording.Companion.shared.ACTIVE ||
                item.status == Recording.Companion.shared.COMPLETE ||
                item.status == Recording.Companion.shared.PARTIAL) {
            return true
        }
        guard let smbRel = item.smbRelativePath, !smbRel.isEmpty, let cfg = smbSecretProvider(), cfg.isConfigured,
              Self.ownsNasFile(savedTarget: item.smbTargetId,
                               currentTarget: SmbRecordingStorage.shared.computeTargetId(config: cfg)) else {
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
