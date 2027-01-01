import Foundation
import Network
import UIKit
import DialbirdCore

/// Platform download host for offline VOD & Plex downloads.
///
/// - On iOS/iPadOS, stores downloads in `Application Support/Dialbird/Downloads` (excluded from iCloud backup).
/// - On tvOS, stores downloads in `.cachesDirectory/Dialbird/Downloads` because tvOS reserves persistent
///   application support storage; exposes `isTvCacheOnly` so the UI surfaces a clear cache-eviction notice.
/// - AppModel pauses shared foreground transfers on background entry. The finite system task
///   gives the downloader time to checkpoint progress for manual resume.
final class AppleVodDownloadManager: NSObject, VodDownloadPlatformHost, @unchecked Sendable {
    #if os(tvOS)
    static let isTvCacheOnly: Bool = true
    #else
    static let isTvCacheOnly: Bool = false
    #endif

    static let shared = AppleVodDownloadManager()

    let downloadsDirectoryURL: URL

    private let lock = NSLock()
    private var maxOfflineStorageBytesProvider: (() -> Int64)?
    private var pathObserverToken: UUID?
    private var hasInitialNetworkPath: Bool = false
    private var isUnmeteredWifiOrEthernet: Bool = false

    #if !os(tvOS)
    // Both are confined to the main queue.
    private var backgroundTaskId: UIBackgroundTaskIdentifier = .invalid
    private var lastActiveCount = 0
    var beginBackgroundTask: (@escaping @Sendable () -> Void) -> UIBackgroundTaskIdentifier
        = AppleVodDownloadManager.beginSystemBackgroundTask
    var endBackgroundTask: (UIBackgroundTaskIdentifier) -> Void = AppleVodDownloadManager.endSystemBackgroundTask
    #endif

    init(customDirectoryURL: URL? = nil) {
        if let customDirectoryURL {
            self.downloadsDirectoryURL = customDirectoryURL
        } else {
            self.downloadsDirectoryURL = Self.defaultDownloadsDirectoryURL()
        }
        super.init()
        ensureDirectoryExists()
        if let existing = AppleNetworkPathObserver.shared.currentSnapshot() {
            self.hasInitialNetworkPath = true
            self.isUnmeteredWifiOrEthernet = existing.isUnmeteredWifiOrEthernet
        }
        self.pathObserverToken = AppleNetworkPathObserver.shared.addPathObserver(deliverInitial: true) { [weak self] snapshot, _ in
            guard let self else { return }
            let isUnmetered = snapshot.isUnmeteredWifiOrEthernet
            self.lock.lock()
            self.hasInitialNetworkPath = true
            self.isUnmeteredWifiOrEthernet = isUnmetered
            self.lock.unlock()
        }
    }

    deinit {
        if let pathObserverToken {
            AppleNetworkPathObserver.shared.removeObserver(pathObserverToken)
        }
    }

    static func defaultDownloadsDirectoryURL() -> URL {
        #if os(tvOS)
        let base = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        #else
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        #endif
        return base
            .appendingPathComponent("Dialbird", isDirectory: true)
            .appendingPathComponent("Downloads", isDirectory: true)
    }

    func setMaxOfflineStorageBytesProvider(_ provider: (() -> Int64)?) {
        lock.lock()
        maxOfflineStorageBytesProvider = provider
        lock.unlock()
    }

    // MARK: - VodDownloadPlatformHost

    var transferRegistry: VodTransferRegistry? { nil }

    func downloadsDirPath() -> String? {
        ensureDirectoryExists()
        return downloadsDirectoryURL.path
    }

    func onDownloadActiveChanged(activeCount: Int32, activeTitle _: String?) {
        #if !os(tvOS)
        let count = max(0, Int(activeCount))
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.lastActiveCount = count
            if count == 0 {
                self.endBackgroundTaskIfNeeded()
            } else {
                self.beginBackgroundTaskIfNeeded()
            }
        }
        #endif
    }

    /// Re-arms the background task after an earlier one expired. The download count does not change when the
    /// app returns to the foreground, so `onDownloadActiveChanged` alone would leave the next exit uncovered.
    /// Call on the main queue.
    func handleSceneActive() {
        #if !os(tvOS)
        if lastActiveCount > 0 {
            beginBackgroundTaskIfNeeded()
        }
        #endif
    }

    func deleteLocalFile(path: String) -> Bool {
        let clean = path.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return false }
        let targetURL = URL(fileURLWithPath: clean).standardizedFileURL
        let rootPath = downloadsDirectoryURL.standardizedFileURL.path
        let normalizedRoot = rootPath.hasSuffix("/") ? rootPath : "\(rootPath)/"
        guard targetURL.path.hasPrefix(normalizedRoot) else {
            return false
        }
        let fm = FileManager.default
        if !fm.fileExists(atPath: targetURL.path) {
            return true
        }
        return (try? fm.removeItem(at: targetURL)) != nil
    }

    func isWifiConnected() -> Bool {
        lock.lock()
        let initialized = hasInitialNetworkPath
        let cached = isUnmeteredWifiOrEthernet
        lock.unlock()
        if initialized {
            return cached
        }
        // A-BUG-3: Avoid cold-start race where NWPathMonitor has not yet delivered its first path.
        if let snap = AppleNetworkPathObserver.shared.awaitInitialSnapshot(timeoutSec: 0.15) {
            let isUnmetered = snap.isUnmeteredWifiOrEthernet
            lock.lock()
            hasInitialNetworkPath = true
            isUnmeteredWifiOrEthernet = isUnmetered
            lock.unlock()
            return isUnmetered
        }
        return false
    }

    func maxOfflineStorageBytes() -> Int64 {
        lock.lock()
        let provider = maxOfflineStorageBytesProvider
        lock.unlock()
        if let provider {
            return max(0, provider())
        }
        // A-BUG-3: Align unattached fallback keys with AppleUserDefaultsPreferencesStore's "dialbird." prefix.
        let defaults = UserDefaults(suiteName: AppModel.appGroupId) ?? .standard
        for key in [
            "dialbird.plex_offline_max_storage_gb",
            "dialbird.offline_max_storage_gb",
            "plex_offline_max_storage_gb",
            "offline_max_storage_gb",
        ] where defaults.object(forKey: key) != nil {
            return Int64(max(0, defaults.integer(forKey: key))) * 1_073_741_824
        }
        return 0
    }

    private func ensureDirectoryExists() {
        let fm = FileManager.default
        if !fm.fileExists(atPath: downloadsDirectoryURL.path) {
            try? fm.createDirectory(at: downloadsDirectoryURL, withIntermediateDirectories: true)
        }
        #if !os(tvOS)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        var mutableURL = downloadsDirectoryURL
        try? mutableURL.setResourceValues(values)
        #endif
    }

    #if !os(tvOS)
    private static func beginSystemBackgroundTask(
        onExpiration: @escaping @Sendable () -> Void
    ) -> UIBackgroundTaskIdentifier {
        UIApplication.shared.beginBackgroundTask(withName: "DialbirdVodDownload") {
            onExpiration()
        }
    }

    private static func endSystemBackgroundTask(_ taskId: UIBackgroundTaskIdentifier) {
        UIApplication.shared.endBackgroundTask(taskId)
    }

    private func beginBackgroundTaskIfNeeded() {
        guard backgroundTaskId == .invalid else { return }
        backgroundTaskId = beginBackgroundTask { [weak self] in
            MainActor.assumeIsolated {
                AppModel.running?.pauseForegroundDownloads()
            }
            self?.endBackgroundTaskIfNeeded()
        }
    }

    private func endBackgroundTaskIfNeeded() {
        let taskId = backgroundTaskId
        if taskId != .invalid {
            backgroundTaskId = .invalid
            endBackgroundTask(taskId)
        }
    }
    #endif
}
