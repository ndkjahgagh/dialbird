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
final class AppleVodDownloadManager: NSObject, VodDownloadPlatformHost, URLSessionDownloadDelegate, @unchecked Sendable {
    #if os(tvOS)
    static let isTvCacheOnly: Bool = true
    #else
    static let isTvCacheOnly: Bool = false
    #endif

    static let shared = AppleVodDownloadManager()
    static let defaultBackgroundSessionIdentifier = "com.dialbird.app.vod.bgdownloads"
    private static let metadataFilename = ".dialbird_bg_transfers.json"

    struct PersistedTransferMetadata: Codable, Equatable, Sendable {
        let downloadId: String
        let destinationFilename: String
        let initialUrlString: String
        let allowPrivateLan: Bool
        let customAuthHeaderNames: [String]
    }

    private struct RedirectPolicyState {
        let initialOrigin: AppleStreamSecurity.NormalizedOrigin?
        let initialTargetIsLan: Bool
        let initialHostIsSplitDnsLan: Bool
        var stillSameOrigin: Bool
        var leftLanZone: Bool
        let customAuthHeaderNames: Set<String>
    }

    let downloadsDirectoryURL: URL
    private let backgroundSessionIdentifier: String
    private var cellularBackgroundSessionIdentifier: String {
        "\(backgroundSessionIdentifier).cellular"
    }

    private let lock = NSLock()
    private var maxOfflineStorageBytesProvider: (() -> Int64)?
    private var pathObserverToken: UUID?
    private var hasInitialNetworkPath: Bool = false
    private var isUnmeteredWifiOrEthernet: Bool = false
    private var backgroundSessionsByCellular: [Bool: URLSession] = [:]
    private var persistedMetadata: [String: PersistedTransferMetadata] = [:]
    private var redirectStates: [String: RedirectPolicyState] = [:]
    private var backgroundEventsCompletionHandlers: [String: () -> Void] = [:]

    #if !os(tvOS)
    // Both are confined to the main queue.
    private var backgroundTaskId: UIBackgroundTaskIdentifier = .invalid
    private var lastActiveCount = 0
    var beginBackgroundTask: (@escaping @Sendable () -> Void) -> UIBackgroundTaskIdentifier
        = AppleVodDownloadManager.beginSystemBackgroundTask
    var endBackgroundTask: (UIBackgroundTaskIdentifier) -> Void = AppleVodDownloadManager.endSystemBackgroundTask
    #endif

    init(
        customDirectoryURL: URL? = nil,
        backgroundSessionIdentifier: String = AppleVodDownloadManager.defaultBackgroundSessionIdentifier
    ) {
        if let customDirectoryURL {
            self.downloadsDirectoryURL = customDirectoryURL
        } else {
            self.downloadsDirectoryURL = Self.defaultDownloadsDirectoryURL()
        }
        self.backgroundSessionIdentifier = backgroundSessionIdentifier
        super.init()
        ensureDirectoryExists()
        self.persistedMetadata = Self.loadPersistedMetadata(from: downloadsDirectoryURL)
        if let existing = AppleNetworkPathObserver.shared.currentSnapshot() {
            self.hasInitialNetworkPath = true
            self.isUnmeteredWifiOrEthernet = existing.isUnmeteredWifiOrEthernet
        }
        self.pathObserverToken = AppleNetworkPathObserver.shared.addPathObserver(deliverInitial: true) { [weak self] snapshot, _ in
            guard let self else { return }
            let isUnmetered = Self.evaluateUnmeteredLanTransport(
                isSatisfied: snapshot.status == .satisfied,
                usesWifiOrEthernet: snapshot.usesWifi || snapshot.usesEthernet,
                isExpensive: snapshot.isExpensive,
                isConstrained: snapshot.isConstrained
            )
            self.lock.lock()
            self.hasInitialNetworkPath = true
            self.isUnmeteredWifiOrEthernet = isUnmetered
            self.lock.unlock()
        }
    }

    static func evaluateUnmeteredLanTransport(
        isSatisfied: Bool,
        usesWifiOrEthernet: Bool,
        isExpensive: Bool,
        isConstrained: Bool
    ) -> Bool {
        isSatisfied && usesWifiOrEthernet && !isExpensive && !isConstrained
    }

    deinit {
        if let pathObserverToken {
            AppleNetworkPathObserver.shared.removeObserver(pathObserverToken)
        }
        lock.lock()
        let bgSessions = Array(backgroundSessionsByCellular.values)
        backgroundSessionsByCellular.removeAll()
        lock.unlock()
        bgSessions.forEach { $0.invalidateAndCancel() }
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

    // MARK: - Finish legacy background URLSession transfers after an OS relaunch

    private static func metadataFileURL(in directory: URL) -> URL {
        directory.appendingPathComponent(metadataFilename, isDirectory: false)
    }

    private static func loadPersistedMetadata(from directory: URL) -> [String: PersistedTransferMetadata] {
        let url = metadataFileURL(in: directory)
        guard let data = try? Data(contentsOf: url),
              let decoded = try? JSONDecoder().decode([String: PersistedTransferMetadata].self, from: data) else {
            return [:]
        }
        return decoded
    }

    /// Caller must hold `lock`.
    private func persistMetadataLocked() {
        let snapshot = persistedMetadata
        let fileUrl = Self.metadataFileURL(in: downloadsDirectoryURL)
        if snapshot.isEmpty {
            try? FileManager.default.removeItem(at: fileUrl)
            return
        }
        if let encoded = try? JSONEncoder().encode(snapshot) {
            try? encoded.write(to: fileUrl, options: [.atomic])
        }
    }

    /// Lazily constructs the background `URLSession` matching `allowsExpensiveAccess`,
    /// using distinct session identifiers for Wi-Fi-only vs cellular-allowed transfers so
    /// changing cellular policy takes effect dynamically on subsequent downloads.
    func backgroundSession(allowsExpensiveAccess: Bool = false) -> URLSession {
        lock.lock()
        defer { lock.unlock() }
        if let existing = backgroundSessionsByCellular[allowsExpensiveAccess] {
            return existing
        }
        let sessionId = allowsExpensiveAccess ? cellularBackgroundSessionIdentifier : backgroundSessionIdentifier
        let cfg = URLSessionConfiguration.background(withIdentifier: sessionId)
        cfg.isDiscretionary = false
        #if !os(tvOS)
        cfg.sessionSendsLaunchEvents = true
        #endif
        cfg.allowsExpensiveNetworkAccess = allowsExpensiveAccess
        cfg.allowsConstrainedNetworkAccess = allowsExpensiveAccess
        cfg.httpCookieStorage = nil
        cfg.httpShouldSetCookies = false
        cfg.urlCredentialStorage = nil
        let session = URLSession(configuration: cfg, delegate: self, delegateQueue: nil)
        backgroundSessionsByCellular[allowsExpensiveAccess] = session
        return session
    }

    /// Registers the system background completion handler delivered by `UIApplicationDelegate.application(_:handleEventsForBackgroundURLSession:completionHandler:)`.
    func handleBackgroundSessionEvents(identifier: String, completionHandler: @escaping () -> Void) {
        let allowsExpensive: Bool
        if identifier == backgroundSessionIdentifier {
            allowsExpensive = false
        } else if identifier == cellularBackgroundSessionIdentifier {
            allowsExpensive = true
        } else {
            completionHandler()
            return
        }
        lock.lock()
        backgroundEventsCompletionHandlers[identifier] = completionHandler
        lock.unlock()
        _ = backgroundSession(allowsExpensiveAccess: allowsExpensive)
    }

    static func sanitizedFilename(_ raw: String) -> String {
        let leaf = (raw as NSString).lastPathComponent.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !leaf.isEmpty, leaf != ".", leaf != "..", !leaf.contains("/"), !leaf.contains("\\") else {
            return ""
        }
        return leaf
    }

    // MARK: - URLSessionTaskDelegate & URLSessionDownloadDelegate

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        let downloadId = task.taskDescription
        lock.lock()
        let state: RedirectPolicyState
        if let downloadId, let existing = redirectStates[downloadId] {
            state = existing
        } else if let downloadId,
                  let meta = persistedMetadata[downloadId],
                  let initialUrl = URL(string: meta.initialUrlString),
                  let origin = AppleStreamSecurity.NormalizedOrigin(url: initialUrl) {
            let isLanHost = AppleStreamSecurity.isPrivateOrLanHostOrTunnel(origin.host)
            state = RedirectPolicyState(
                initialOrigin: origin,
                initialTargetIsLan: meta.allowPrivateLan,
                initialHostIsSplitDnsLan: meta.allowPrivateLan && !isLanHost,
                stillSameOrigin: true,
                leftLanZone: false,
                customAuthHeaderNames: Set(meta.customAuthHeaderNames)
            )
        } else if let origUrl = task.originalRequest?.url,
                  let origin = AppleStreamSecurity.NormalizedOrigin(url: origUrl) {
            // Fail closed on unknown relaunched tasks: do not grant private-LAN access.
            state = RedirectPolicyState(
                initialOrigin: origin,
                initialTargetIsLan: false,
                initialHostIsSplitDnsLan: false,
                stillSameOrigin: true,
                leftLanZone: false,
                customAuthHeaderNames: []
            )
        } else {
            lock.unlock()
            completionHandler(nil)
            return
        }
        lock.unlock()

        let eval = OriginScopedRedirectDelegate.evaluateRedirect(
            from: response.url ?? task.currentRequest?.url,
            initialOrigin: state.initialOrigin,
            initialTargetIsLan: state.initialTargetIsLan,
            initialHostIsSplitDnsLan: state.initialHostIsSplitDnsLan,
            stillSameOrigin: state.stillSameOrigin,
            leftLanZone: state.leftLanZone,
            newRequest: request,
            customAuthHeaderNames: state.customAuthHeaderNames,
            blockHttpsDowngrade: true
        )
        if let downloadId {
            lock.lock()
            redirectStates[downloadId] = RedirectPolicyState(
                initialOrigin: state.initialOrigin,
                initialTargetIsLan: state.initialTargetIsLan,
                initialHostIsSplitDnsLan: state.initialHostIsSplitDnsLan,
                stillSameOrigin: eval.nextSameOrigin,
                leftLanZone: eval.nextLeftLanZone,
                customAuthHeaderNames: state.customAuthHeaderNames
            )
            lock.unlock()
        }
        completionHandler(eval.request)
    }

    func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didWriteData bytesWritten: Int64,
        totalBytesWritten: Int64,
        totalBytesExpectedToWrite: Int64
    ) {
        let maxQuota = maxOfflineStorageBytes()
        if maxQuota > 0 && totalBytesWritten > maxQuota {
            downloadTask.cancel()
            return
        }
    }

    func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didFinishDownloadingTo location: URL
    ) {
        guard let downloadId = downloadTask.taskDescription else { return }
        lock.lock()
        let persisted = persistedMetadata.removeValue(forKey: downloadId)
        redirectStates.removeValue(forKey: downloadId)
        persistMetadataLocked()
        lock.unlock()

        let preferredName = persisted?.destinationFilename
        let filename = preferredName.flatMap { Self.sanitizedFilename($0).isEmpty ? nil : Self.sanitizedFilename($0) }
            ?? Self.sanitizedFilename("\(downloadId).mp4")
        guard !filename.isEmpty else { return }
        ensureDirectoryExists()
        let destinationURL = downloadsDirectoryURL.appendingPathComponent(filename, isDirectory: false).standardizedFileURL
        let rootPath = downloadsDirectoryURL.standardizedFileURL.path
        let normalizedRoot = rootPath.hasSuffix("/") ? rootPath : "\(rootPath)/"
        guard destinationURL.path.hasPrefix(normalizedRoot) else { return }
        let fm = FileManager.default
        if fm.fileExists(atPath: destinationURL.path) {
            _ = try? fm.replaceItemAt(destinationURL, withItemAt: location)
        } else {
            try? fm.moveItem(at: location, to: destinationURL)
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard error != nil, let downloadId = task.taskDescription else { return }
        lock.lock()
        defer { lock.unlock() }
        redirectStates.removeValue(forKey: downloadId)
        persistedMetadata.removeValue(forKey: downloadId)
        persistMetadataLocked()
    }

    func urlSessionDidFinishEvents(forBackgroundURLSession session: URLSession) {
        let sessionId = session.configuration.identifier
        lock.lock()
        let handler: (() -> Void)?
        if let sessionId {
            handler = backgroundEventsCompletionHandlers.removeValue(forKey: sessionId)
        } else {
            handler = nil
        }
        lock.unlock()
        if let handler {
            DispatchQueue.main.async {
                handler()
            }
        }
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

    // MARK: - Plex Offline Downloads

    /// Shared enqueue owns validation, server-scoped IDs, subtitles and marker persistence.
    func enqueuePlexDownload(
        container: DialbirdAppleContainer,
        item: PlexMediaItem,
        mode: PlexDownloadMode,
        onSettled: @escaping @MainActor () -> Void
    ) {
        container.store.enqueuePlexDownload(item: item, mode: mode, onSettled: {
            Task { @MainActor in onSettled() }
        })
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
