import Foundation
import DialbirdCore

/// Unified Apple DVR delegate routing recording requests to:
/// 1) Paired Windows Desktop LAN DVR Companion (`:dvr-agent`) for closed-app PC + NAS recording, and/or
/// 2) Direct AMSMB2 NAS deletion, size probes, and shared playback staging.
final class AppleDvrBridge: NSObject, AppleDvrDelegate {
    private let companion: LanDvrCompanionClient
    private let smb: AppleSmbClient
    private let smbSecretProvider: () -> SmbDvrConfig?
    private let originLabel: String
    private let stagingQueue = DispatchQueue(label: "com.dialbird.smb.staging")
    private let cacheDir: URL

    init(
        companion: LanDvrCompanionClient,
        smb: AppleSmbClient = .shared,
        originLabel: String,
        smbSecretProvider: @escaping () -> SmbDvrConfig?
    ) {
        self.companion = companion
        self.smb = smb
        self.originLabel = originLabel
        self.smbSecretProvider = smbSecretProvider
        let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        self.cacheDir = caches.appendingPathComponent("DialbirdSmbPlayback", isDirectory: true)
        try? FileManager.default.createDirectory(at: cacheDir, withIntermediateDirectories: true)
        super.init()
    }

    func scheduleRecording(item: Recording, prePaddingMinutes: Int32, postPaddingMinutes: Int32) -> Recording {
        guard companion.currentServer != nil else {
            return item
        }
        let semaphore = DispatchSemaphore(value: 0)
        var scheduled = item
        Task.detached { [weak self] in
            guard let self else {
                semaphore.signal()
                return
            }
            if let remote = try? await self.companion.scheduleRecording(item: item, originDevice: self.originLabel) {
                scheduled = AppleModelBuilders.shared.copyRecordingWith(
                    item: item,
                    status: remote.status,
                    detail: remote.detail,
                    smbRelativePath: remote.smbRelativePath,
                    smbTargetId: item.smbTargetId
                )
            }
            semaphore.signal()
        }
        _ = semaphore.wait(timeout: .now() + 10)
        return scheduled
    }

    func scheduleAutoDvrRecording(
        item: Recording,
        prePaddingMinutes: Int32,
        postPaddingMinutes: Int32,
        trims: [ScheduledWindowTrim]
    ) {
        guard companion.currentServer != nil else { return }
        let semaphore = DispatchSemaphore(value: 0)
        Task.detached { [weak self] in
            guard let self else {
                semaphore.signal()
                return
            }
            for trim in trims {
                try? await self.companion.cancelRecording(id: trim.recordingId)
            }
            _ = try? await self.companion.scheduleRecording(item: item, originDevice: self.originLabel)
            semaphore.signal()
        }
        _ = semaphore.wait(timeout: .now() + 10)
    }

    func stopRecording(recordingId: String) {
        guard companion.currentServer != nil else { return }
        Task.detached { [weak self] in
            try? await self?.companion.cancelRecording(id: recordingId)
        }
    }

    func removeRecording(item: Recording, forceRemoveRowOnly: Bool) -> RecordingRemoveResult {
        if forceRemoveRowOnly {
            return AppleResultFactories.shared.recordingRemoved()
        }
        if item.originDevice?.contains("Companion") == true || companion.currentServer != nil {
            let semaphore = DispatchSemaphore(value: 0)
            Task.detached { [weak self] in
                try? await self?.companion.deleteRecording(id: item.id)
                semaphore.signal()
            }
            _ = semaphore.wait(timeout: .now() + 8)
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
        if let loop = companion.playbackLoopbackUrl(recordingId: item.id, partIndex: 0) {
            uris.append(loop)
        }
        if let smbRel = item.smbRelativePath, !smbRel.isEmpty, let cfg = smbSecretProvider(), cfg.isConfigured {
            // Stage SMB file into local cache for smooth seekable playback when Companion HTTP stream isn't used.
            let localFile = cacheDir.appendingPathComponent("\(item.id).ts")
            if FileManager.default.fileExists(atPath: localFile.path) {
                uris.append(localFile.absoluteString)
            } else {
                let semaphore = DispatchSemaphore(value: 0)
                var stagedUrl: String?
                Task.detached { [weak self] in
                    guard let self else {
                        semaphore.signal()
                        return
                    }
                    if let data = try? await self.smb.readFileData(config: cfg, relativePath: smbRel), !data.isEmpty {
                        try? data.write(to: localFile, options: .atomic)
                        stagedUrl = localFile.absoluteString
                    }
                    semaphore.signal()
                }
                _ = semaphore.wait(timeout: .now() + 15)
                if let stagedUrl {
                    uris.append(stagedUrl)
                }
            }
        }
        return uris
    }

    func isChasePlayReady(item: Recording) -> Bool {
        if companion.currentServer != nil &&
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
}
