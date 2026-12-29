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

    static let defaultBackgroundSessionIdentifier = "com.dialbird.app.vod.bgdownloads"

    struct BackgroundTransferHandlers {
        var destinationFilename: String
        var onProgress: (@Sendable (Int64, Int64) -> Void)?
        var onCompletion: (@Sendable (Result<URL, Error>) -> Void)?
    }

    let downloadsDirectoryURL: URL
    private let backgroundSessionIdentifier: String

    private let lock = NSLock()
    private var maxOfflineStorageBytesProvider: (() -> Int64)?
    private var pathObserverToken: UUID?
    private var hasInitialNetworkPath: Bool = false
    private var isUnmeteredWifiOrEthernet: Bool = false
    private var backgroundSessionStorage: URLSession?
    private var activeBackgroundTasks: [String: URLSessionDownloadTask] = [:]
    private var taskIdToDownloadId: [Int: String] = [:]
    private var transferHandlers: [String: BackgroundTransferHandlers] = [:]
    private var pausedResumeData: [String: Data] = [:]
    private var backgroundEventsCompletionHandler: (() -> Void)?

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
        let bgSession = backgroundSessionStorage
        backgroundSessionStorage = nil
        lock.unlock()
        bgSession?.invalidateAndCancel()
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

    // MARK: - Background URLSession Transfers (`URLSessionConfiguration.background`)

    /// Lazily constructs the background `URLSession` so unit tests creating multiple instances
    /// never collide on duplicate background session identifiers.
    func backgroundSession(allowsExpensiveAccess: Bool = false) -> URLSession {
        lock.lock()
        defer { lock.unlock() }
        if let existing = backgroundSessionStorage {
            return existing
        }
        let cfg = URLSessionConfiguration.background(withIdentifier: backgroundSessionIdentifier)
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
        backgroundSessionStorage = session
        return session
    }

    /// Registers the system background completion handler delivered by `UIApplicationDelegate.application(_:handleEventsForBackgroundURLSession:completionHandler:)`.
    func handleBackgroundSessionEvents(identifier: String, completionHandler: @escaping () -> Void) {
        guard identifier == backgroundSessionIdentifier else {
            completionHandler()
            return
        }
        lock.lock()
        backgroundEventsCompletionHandler = completionHandler
        lock.unlock()
        _ = backgroundSession()
    }

    /// Starts or resumes a background-capable offline media download inside `downloadsDirectoryURL`.
    @discardableResult
    func startBackgroundDownload(
        downloadId: String,
        request: URLRequest,
        destinationFilename: String,
        allowCellular: Bool = false,
        onProgress: (@Sendable (Int64, Int64) -> Void)? = nil,
        onCompletion: (@Sendable (Result<URL, Error>) -> Void)? = nil
    ) -> Bool {
        guard let url = request.url, AppleStreamSecurity.isAllowedNetworkMediaURL(url) else {
            return false
        }
        let safeFilename = Self.sanitizedFilename(destinationFilename)
        guard !safeFilename.isEmpty else { return false }
        ensureDirectoryExists()

        let session = backgroundSession(allowsExpensiveAccess: allowCellular)
        lock.lock()
        let resumeData = pausedResumeData.removeValue(forKey: downloadId)
        let task: URLSessionDownloadTask
        if let resumeData {
            task = session.downloadTask(withResumeData: resumeData)
        } else {
            task = session.downloadTask(with: request)
        }
        task.taskDescription = downloadId
        activeBackgroundTasks[downloadId] = task
        taskIdToDownloadId[task.taskIdentifier] = downloadId
        transferHandlers[downloadId] = BackgroundTransferHandlers(
            destinationFilename: safeFilename,
            onProgress: onProgress,
            onCompletion: onCompletion
        )
        lock.unlock()
        task.resume()
        return true
    }

    func pauseBackgroundDownload(downloadId: String) {
        lock.lock()
        let task = activeBackgroundTasks.removeValue(forKey: downloadId)
        if let task {
            taskIdToDownloadId.removeValue(forKey: task.taskIdentifier)
        }
        lock.unlock()
        task?.cancel(byProducingResumeData: { [weak self] data in
            guard let self, let data, !data.isEmpty else { return }
            self.lock.lock()
            self.pausedResumeData[downloadId] = data
            self.lock.unlock()
        })
    }

    func cancelBackgroundDownload(downloadId: String) {
        lock.lock()
        let task = activeBackgroundTasks.removeValue(forKey: downloadId)
        if let task {
            taskIdToDownloadId.removeValue(forKey: task.taskIdentifier)
        }
        pausedResumeData.removeValue(forKey: downloadId)
        transferHandlers.removeValue(forKey: downloadId)
        lock.unlock()
        task?.cancel()
    }

    static func sanitizedFilename(_ raw: String) -> String {
        let leaf = (raw as NSString).lastPathComponent.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !leaf.isEmpty, leaf != ".", leaf != "..", !leaf.contains("/"), !leaf.contains("\\") else {
            return ""
        }
        return leaf
    }

    // MARK: - URLSessionDownloadDelegate

    func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didWriteData bytesWritten: Int64,
        totalBytesWritten: Int64,
        totalBytesExpectedToWrite: Int64
    ) {
        let downloadId = downloadIdForTask(downloadTask)
        let maxQuota = maxOfflineStorageBytes()
        if maxQuota > 0 && totalBytesWritten > maxQuota {
            downloadTask.cancel()
            return
        }
        guard let downloadId else { return }
        lock.lock()
        let handler = transferHandlers[downloadId]?.onProgress
        lock.unlock()
        handler?(totalBytesWritten, totalBytesExpectedToWrite)
    }

    func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didFinishDownloadingTo location: URL
    ) {
        let downloadId = downloadIdForTask(downloadTask) ?? downloadTask.taskDescription ?? UUID().uuidString
        lock.lock()
        let handlers = transferHandlers.removeValue(forKey: downloadId)
        activeBackgroundTasks.removeValue(forKey: downloadId)
        taskIdToDownloadId.removeValue(forKey: downloadTask.taskIdentifier)
        lock.unlock()

        let filename = handlers?.destinationFilename.isEmpty == false
            ? handlers!.destinationFilename
            : Self.sanitizedFilename("\(downloadId).mp4")
        guard !filename.isEmpty else { return }
        ensureDirectoryExists()
        let destinationURL = downloadsDirectoryURL.appendingPathComponent(filename, isDirectory: false).standardizedFileURL
        let rootPath = downloadsDirectoryURL.standardizedFileURL.path
        let normalizedRoot = rootPath.hasSuffix("/") ? rootPath : "\(rootPath)/"
        guard destinationURL.path.hasPrefix(normalizedRoot) else {
            handlers?.onCompletion?(.failure(CocoaError(.fileWriteNoPermission)))
            return
        }
        do {
            let fm = FileManager.default
            if fm.fileExists(atPath: destinationURL.path) {
                try fm.removeItem(at: destinationURL)
            }
            try fm.moveItem(at: location, to: destinationURL)
            handlers?.onCompletion?(.success(destinationURL))
        } catch {
            handlers?.onCompletion?(.failure(error))
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let error else { return }
        let downloadId = downloadIdForTask(task)
        let nsErr = error as NSError
        if let resumeData = nsErr.userInfo[NSURLSessionDownloadTaskResumeData] as? Data,
           let downloadId, !resumeData.isEmpty {
            lock.lock()
            pausedResumeData[downloadId] = resumeData
            lock.unlock()
        }
        guard let downloadId else { return }
        lock.lock()
        let handler = transferHandlers.removeValue(forKey: downloadId)?.onCompletion
        activeBackgroundTasks.removeValue(forKey: downloadId)
        taskIdToDownloadId.removeValue(forKey: task.taskIdentifier)
        lock.unlock()
        handler?(.failure(error))
    }

    func urlSessionDidFinishEvents(forBackgroundURLSession session: URLSession) {
        lock.lock()
        let handler = backgroundEventsCompletionHandler
        backgroundEventsCompletionHandler = nil
        lock.unlock()
        if let handler {
            DispatchQueue.main.async {
                handler()
            }
        }
    }

    private func downloadIdForTask(_ task: URLSessionTask) -> String? {
        lock.lock()
        let mapped = taskIdToDownloadId[task.taskIdentifier]
        lock.unlock()
        return mapped ?? task.taskDescription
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
