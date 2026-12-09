import Foundation
import Network
import UIKit
import DialbirdCore

/// Platform download host and resumable HTTP Range transfer helper for offline VOD items.
///
/// - On iOS/iPadOS, stores downloads in `Application Support/Dialbird/Downloads` (excluded from iCloud backup).
/// - On tvOS, stores downloads in `.cachesDirectory/Dialbird/Downloads` because tvOS reserves persistent
///   application support storage; exposes `isTvCacheOnly` so the UI surfaces a clear cache-eviction notice.
final class AppleVodDownloadManager: NSObject, VodDownloadPlatformHost, URLSessionDataDelegate {
    struct TransferProgress {
        let downloadId: String
        let bytesDownloaded: Int64
        let totalBytes: Int64
    }

    enum TransferError: Error, LocalizedError {
        case invalidPath
        case httpStatus(Int)
        case cancelled

        var errorDescription: String? {
            switch self {
            case .invalidPath: return "Download path escaped downloads directory."
            case .httpStatus(let code): return "HTTP download failed with status \(code)."
            case .cancelled: return "Download paused or cancelled."
            }
        }
    }

    #if os(tvOS)
    static let isTvCacheOnly: Bool = true
    #else
    static let isTvCacheOnly: Bool = false
    #endif

    let downloadsDirectoryURL: URL

    private let lock = NSLock()
    private var activeCount: Int = 0
    private var activeTitle: String?
    private var onActiveChangedHandler: ((Int, String?) -> Void)?
    private let pathMonitor = NWPathMonitor()
    private let pathMonitorQueue = DispatchQueue(label: "com.dialbird.vod.netmonitor")
    private var isUnmeteredWifiOrEthernet: Bool = false
    #if !os(tvOS)
    private var backgroundTaskId: UIBackgroundTaskIdentifier = .invalid
    #endif

    private lazy var session: URLSession = {
        let config = URLSessionConfiguration.default
        config.waitsForConnectivity = true
        config.timeoutIntervalForRequest = 30
        config.timeoutIntervalForResource = 60 * 60 * 6
        return URLSession(configuration: config, delegate: self, delegateQueue: nil)
    }()

    private final class ActiveTransfer {
        let downloadId: String
        let partURL: URL
        let destinationURL: URL
        let existingPartBytes: Int64
        var bytesWritten: Int64
        var totalBytes: Int64
        var fileHandle: FileHandle?
        var task: URLSessionDataTask?
        var pausedByUser = false
        var cancelledByUser = false
        let onProgress: ((TransferProgress) -> Void)?
        let onCompletion: (Result<URL, Error>) -> Void

        init(
            downloadId: String,
            partURL: URL,
            destinationURL: URL,
            existingPartBytes: Int64,
            onProgress: ((TransferProgress) -> Void)?,
            onCompletion: @escaping (Result<URL, Error>) -> Void
        ) {
            self.downloadId = downloadId
            self.partURL = partURL
            self.destinationURL = destinationURL
            self.existingPartBytes = existingPartBytes
            self.bytesWritten = existingPartBytes
            self.totalBytes = -1
            self.onProgress = onProgress
            self.onCompletion = onCompletion
        }
    }

    private var transfersByTaskId: [Int: ActiveTransfer] = [:]
    private var transfersByDownloadId: [String: ActiveTransfer] = [:]

    init(customDirectoryURL: URL? = nil) {
        if let customDirectoryURL {
            self.downloadsDirectoryURL = customDirectoryURL
        } else {
            self.downloadsDirectoryURL = Self.defaultDownloadsDirectoryURL()
        }
        super.init()
        ensureDirectoryExists()
        pathMonitor.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            let isUnmetered = Self.evaluateUnmeteredLanTransport(
                isSatisfied: path.status == .satisfied,
                usesWifiOrEthernet: path.usesInterfaceType(.wifi) || path.usesInterfaceType(.wiredEthernet),
                isExpensive: path.isExpensive,
                isConstrained: path.isConstrained
            )
            self.lock.lock()
            self.isUnmeteredWifiOrEthernet = isUnmetered
            self.lock.unlock()
        }
        pathMonitor.start(queue: pathMonitorQueue)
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
        pathMonitor.cancel()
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

    var currentActiveCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return activeCount
    }

    var currentActiveTitle: String? {
        lock.lock()
        defer { lock.unlock() }
        return activeTitle
    }

    func setOnActiveChanged(_ handler: ((Int, String?) -> Void)?) {
        lock.lock()
        onActiveChangedHandler = handler
        lock.unlock()
    }

    // MARK: - VodDownloadPlatformHost

    func downloadsDirPath() -> String? {
        ensureDirectoryExists()
        return downloadsDirectoryURL.path
    }

    func onDownloadActiveChanged(activeCount: Int32, activeTitle: String?) {
        let count = max(0, Int(activeCount))
        lock.lock()
        self.activeCount = count
        self.activeTitle = activeTitle
        let handler = onActiveChangedHandler
        lock.unlock()

        #if !os(tvOS)
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            if count > 0 && self.backgroundTaskId == .invalid {
                self.backgroundTaskId = UIApplication.shared.beginBackgroundTask(withName: "DialbirdVodDownload") { [weak self] in
                    self?.endBackgroundTaskIfNeeded()
                }
            } else if count == 0 {
                self.endBackgroundTaskIfNeeded()
            }
        }
        #endif
        handler?(count, activeTitle)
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
        defer { lock.unlock() }
        return isUnmeteredWifiOrEthernet
    }

    func maxOfflineStorageBytes() -> Int64 {
        let defaults = UserDefaults(suiteName: AppModel.appGroupId) ?? .standard
        return Int64(max(0, defaults.integer(forKey: "offline_max_storage_gb"))) * 1_073_741_824
    }

    // MARK: - Plex Offline Downloads (Original, QSV Transcoded, Sidecars, Markers, Smart Next-N & Outbox)

    struct PlexOfflineMarkerDTO: Codable, Equatable {
        var id: Int64
        var type: String
        var startTimeOffsetMs: Int64
        var endTimeOffsetMs: Int64
        var final: Bool
    }

    struct PlexOfflineSubtitleDTO: Codable, Equatable {
        var streamId: Int64
        var language: String
        var languageCode: String
        var displayTitle: String
        var codec: String
        var url: String
        var isDefault: Bool
        var isForced: Bool
    }

    static func plexDownloadFileName(downloadId: String, mode: PlexDownloadMode, containerExt: String) -> String {
        let cleanId = downloadId
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "\\", with: "_")
            .replacingOccurrences(of: "..", with: "_")
        let cleanExt = containerExt.trimmingCharacters(in: CharacterSet(charactersIn: ". /\\")).lowercased()
        let resolvedExt = (mode == .original && !cleanExt.isEmpty) ? cleanExt : "mp4"
        return "\(cleanId)_\(mode.name.lowercased()).\(resolvedExt)"
    }

    func resolveSafePlexSidecarURL(downloadId: String, streamId: Int64, ext: String) throws -> URL {
        let cleanExt = ext.trimmingCharacters(in: CharacterSet(charactersIn: ". /\\")).lowercased()
        let safeExt = cleanExt.isEmpty ? "srt" : cleanExt
        return try resolveSafeTargetURL(fileName: "\(downloadId)_sub_\(streamId).\(safeExt)")
    }

    func resolveSafePlexMarkersURL(downloadId: String) throws -> URL {
        return try resolveSafeTargetURL(fileName: "\(downloadId)_markers.json")
    }

    @discardableResult
    func savePlexMarkers(downloadId: String, markers: [PlexMarker]) throws -> URL {
        ensureDirectoryExists()
        let url = try resolveSafePlexMarkersURL(downloadId: downloadId)
        let dtos = markers.map {
            PlexOfflineMarkerDTO(
                id: $0.id,
                type: $0.type,
                startTimeOffsetMs: $0.startTimeOffsetMs,
                endTimeOffsetMs: $0.endTimeOffsetMs,
                final: $0.final
            )
        }
        let data = try JSONEncoder().encode(dtos)
        try data.write(to: url, options: [.atomic])
        return url
    }

    func loadPlexMarkers(downloadId: String) -> [PlexMarker] {
        guard let url = try? resolveSafePlexMarkersURL(downloadId: downloadId),
              let data = try? Data(contentsOf: url),
              let dtos = try? JSONDecoder().decode([PlexOfflineMarkerDTO].self, from: data) else {
            return []
        }
        return dtos.map {
            PlexMarker(
                id: $0.id,
                type: $0.type,
                startTimeOffsetMs: $0.startTimeOffsetMs,
                endTimeOffsetMs: $0.endTimeOffsetMs,
                final: $0.final
            )
        }
    }

    @discardableResult
    func savePlexSubtitleSidecarsManifest(downloadId: String, sidecars: [PlexExternalSubtitle]) throws -> URL {
        ensureDirectoryExists()
        let url = try resolveSafeTargetURL(fileName: "\(downloadId)_sidecars.json")
        let dtos = sidecars.map {
            PlexOfflineSubtitleDTO(
                streamId: $0.streamId,
                language: $0.language,
                languageCode: $0.languageCode,
                displayTitle: $0.displayTitle,
                codec: $0.codec,
                url: $0.url,
                isDefault: $0.isDefault,
                isForced: $0.isForced
            )
        }
        let data = try JSONEncoder().encode(dtos)
        try data.write(to: url, options: [.atomic])
        return url
    }

    func loadPlexSubtitleSidecarsManifest(downloadId: String) -> [PlexExternalSubtitle] {
        guard let url = try? resolveSafeTargetURL(fileName: "\(downloadId)_sidecars.json"),
              let data = try? Data(contentsOf: url),
              let dtos = try? JSONDecoder().decode([PlexOfflineSubtitleDTO].self, from: data) else {
            return []
        }
        return dtos.map {
            PlexExternalSubtitle(
                streamId: $0.streamId,
                language: $0.language,
                languageCode: $0.languageCode,
                displayTitle: $0.displayTitle,
                codec: $0.codec,
                url: $0.url,
                isDefault: $0.isDefault,
                isForced: $0.isForced
            )
        }
    }

    /// Enqueues a Plex offline download (`ORIGINAL` direct range or server-transcoded QSV `TRANSCODED_*`)
    /// through KMP `DialbirdStore`, persisting local markers/sidecar metadata and syncing Smart Next-N rules.
    func enqueuePlexDownload(
        container: DialbirdAppleContainer,
        item: PlexMediaItem,
        mode: PlexDownloadMode,
        markers: [PlexMarker]? = nil,
        sidecars: [PlexExternalSubtitle]? = nil
    ) {
        let downloadId = container.store.vodDownloadController.buildDownloadId(
            profileId: container.activeProfile.id,
            itemKind: item.type.caseInsensitiveCompare("episode") == .orderedSame ? "plex_episode" : "plex_movie",
            itemId: item.ratingKey
        )
        if let markers, !markers.isEmpty {
            _ = try? savePlexMarkers(downloadId: downloadId, markers: markers)
        } else if !item.markers.isEmpty {
            _ = try? savePlexMarkers(downloadId: downloadId, markers: item.markers)
        }
        if let sidecars, !sidecars.isEmpty {
            _ = try? savePlexSubtitleSidecarsManifest(downloadId: downloadId, sidecars: sidecars)
        }
        container.store.enqueuePlexDownload(item: item, mode: mode)
    }

    /// Queues offline resume/watched progress into `plex_offline_progress_outbox` for conflict-safe
    /// reconciliation on reconnect (never overwriting an already-watched server state).
    func queueOfflinePlexProgress(
        container: DialbirdAppleContainer,
        ratingKey: String,
        positionMs: Int64,
        durationMs: Int64,
        markedWatched: Bool,
        expectedProfileId: String? = nil,
        serverMachineIdOverride: String? = nil,
        userUuidOverride: String? = nil
    ) async {
        let state = container.uiState.value
        let resolvedProfileId = expectedProfileId ?? state.activeProfile.id
        let resolvedMachineId = serverMachineIdOverride ?? (state.plex.serverMachineId.isEmpty ? nil : state.plex.serverMachineId)
        let resolvedUserUuid = userUuidOverride ?? (state.plex.activeHomeUserUuid.isEmpty ? nil : state.plex.activeHomeUserUuid)
        try? await container.store.plexController.queueOfflineProgress(
            ratingKey: ratingKey,
            positionMs: positionMs,
            durationMs: durationMs,
            markedWatched: markedWatched,
            expectedProfileId: resolvedProfileId,
            serverMachineIdOverride: resolvedMachineId,
            userUuidOverride: resolvedUserUuid
        )
    }

    /// Replays pending `plex_offline_progress_outbox` entries via KMP `PlexOfflineOutboxSyncer`
    /// and prunes watched smart-rule episodes only after server sync is confirmed.
    @discardableResult
    func flushPlexOfflineOutboxAndPrune(container: DialbirdAppleContainer) async -> Int {
        let flushedNum = try? await container.store.plexController.flushOfflineProgressOutbox()
        let flushed = Int((flushedNum as? NSNumber)?.int32Value ?? 0)
        if flushed > 0 {
            let plex = container.uiState.value.plex
            _ = try? await container.store.vodDownloadController.pruneWatchedPlexDownloadsIfSynced(
                profileId: container.activeProfile.id,
                watchedRatingKeys: Set<String>(),
                seriesRatingKey: nil,
                serverMachineId: plex.serverMachineId.isEmpty ? nil : plex.serverMachineId,
                plexUserUuid: plex.activeHomeUserUuid.isEmpty ? nil : plex.activeHomeUserUuid
            )
        }
        return flushed
    }

    // MARK: - Resumable HTTP Range Download Helper

    func resolveSafeTargetURL(fileName: String) throws -> URL {
        let sanitized = fileName
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "\\", with: "_")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard !sanitized.isEmpty, sanitized != ".", sanitized != "..", !sanitized.contains("..") else {
            throw TransferError.invalidPath
        }
        let root = downloadsDirectoryURL.standardizedFileURL
        let candidate = root.appendingPathComponent(sanitized, isDirectory: false).standardizedFileURL
        let rootPrefix = root.path.hasSuffix("/") ? root.path : "\(root.path)/"
        guard candidate.path.hasPrefix(rootPrefix) else {
            throw TransferError.invalidPath
        }
        return candidate
    }

    @discardableResult
    func startRangeDownload(
        downloadId: String,
        url: URL,
        headers: [String: String] = [:],
        fileName: String,
        onProgress: ((TransferProgress) -> Void)? = nil,
        onCompletion: @escaping (Result<URL, Error>) -> Void
    ) -> URLSessionDataTask? {
        ensureDirectoryExists()
        let destinationURL: URL
        do {
            destinationURL = try resolveSafeTargetURL(fileName: fileName)
        } catch {
            onCompletion(.failure(error))
            return nil
        }

        let partURL = URL(fileURLWithPath: destinationURL.path + ".part")
        let existingSize = Int64((try? FileManager.default.attributesOfItem(atPath: partURL.path)[.size] as? NSNumber)?.int64Value ?? 0)

        var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 30)
        for (k, v) in headers where !k.isEmpty {
            req.setValue(v, forHTTPHeaderField: k)
        }
        if existingSize > 0 {
            req.setValue("bytes=\(existingSize)-", forHTTPHeaderField: "Range")
        }

        let transfer = ActiveTransfer(
            downloadId: downloadId,
            partURL: partURL,
            destinationURL: destinationURL,
            existingPartBytes: existingSize,
            onProgress: onProgress,
            onCompletion: onCompletion
        )
        let task = session.dataTask(with: req)
        transfer.task = task

        lock.lock()
        transfersByTaskId[task.taskIdentifier] = transfer
        transfersByDownloadId[downloadId] = transfer
        lock.unlock()

        task.resume()
        return task
    }

    func pauseRangeDownload(downloadId: String) {
        lock.lock()
        let transfer = transfersByDownloadId[downloadId]
        transfer?.pausedByUser = true
        let task = transfer?.task
        lock.unlock()
        task?.cancel()
    }

    func cancelRangeDownload(downloadId: String) {
        lock.lock()
        let transfer = transfersByDownloadId[downloadId]
        transfer?.cancelledByUser = true
        let task = transfer?.task
        lock.unlock()
        task?.cancel()
    }

    // MARK: - URLSessionDataDelegate

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        lock.lock()
        let transfer = transfersByTaskId[dataTask.taskIdentifier]
        lock.unlock()
        guard let transfer else {
            completionHandler(.cancel)
            return
        }
        guard let http = response as? HTTPURLResponse else {
            completionHandler(.cancel)
            return
        }
        guard (200...299).contains(http.statusCode) else {
            completionHandler(.cancel)
            finishTransfer(task: dataTask, transfer: transfer, result: .failure(TransferError.httpStatus(http.statusCode)))
            return
        }

        let isPartial = http.statusCode == 206 && transfer.existingPartBytes > 0
        let contentLen = http.expectedContentLength
        if isPartial {
            transfer.bytesWritten = transfer.existingPartBytes
            transfer.totalBytes = contentLen > 0 ? (transfer.existingPartBytes + contentLen) : -1
        } else {
            transfer.bytesWritten = 0
            transfer.totalBytes = contentLen > 0 ? contentLen : -1
            if FileManager.default.fileExists(atPath: transfer.partURL.path) {
                try? FileManager.default.removeItem(at: transfer.partURL)
            }
        }

        if !FileManager.default.fileExists(atPath: transfer.partURL.path) {
            FileManager.default.createFile(atPath: transfer.partURL.path, contents: nil)
        }
        guard let handle = try? FileHandle(forWritingTo: transfer.partURL) else {
            completionHandler(.cancel)
            finishTransfer(task: dataTask, transfer: transfer, result: .failure(TransferError.invalidPath))
            return
        }
        if isPartial {
            _ = try? handle.seekToEnd()
        }
        transfer.fileHandle = handle
        transfer.onProgress?(TransferProgress(
            downloadId: transfer.downloadId,
            bytesDownloaded: transfer.bytesWritten,
            totalBytes: transfer.totalBytes
        ))
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        lock.lock()
        let transfer = transfersByTaskId[dataTask.taskIdentifier]
        lock.unlock()
        guard let transfer, let handle = transfer.fileHandle else { return }
        do {
            try handle.write(contentsOf: data)
            transfer.bytesWritten += Int64(data.count)
            transfer.onProgress?(TransferProgress(
                downloadId: transfer.downloadId,
                bytesDownloaded: transfer.bytesWritten,
                totalBytes: transfer.totalBytes
            ))
        } catch {
            dataTask.cancel()
            finishTransfer(task: dataTask, transfer: transfer, result: .failure(error))
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        lock.lock()
        let transfer = transfersByTaskId[task.taskIdentifier]
        lock.unlock()
        guard let transfer else { return }

        try? transfer.fileHandle?.synchronize()
        try? transfer.fileHandle?.close()
        transfer.fileHandle = nil

        if transfer.cancelledByUser {
            try? FileManager.default.removeItem(at: transfer.partURL)
            finishTransfer(task: task, transfer: transfer, result: .failure(TransferError.cancelled))
            return
        }
        if transfer.pausedByUser {
            finishTransfer(task: task, transfer: transfer, result: .failure(TransferError.cancelled))
            return
        }
        if let error {
            finishTransfer(task: task, transfer: transfer, result: .failure(error))
            return
        }
        do {
            if FileManager.default.fileExists(atPath: transfer.destinationURL.path) {
                try FileManager.default.removeItem(at: transfer.destinationURL)
            }
            try FileManager.default.moveItem(at: transfer.partURL, to: transfer.destinationURL)
            finishTransfer(task: task, transfer: transfer, result: .success(transfer.destinationURL))
        } catch {
            finishTransfer(task: task, transfer: transfer, result: .failure(error))
        }
    }

    private func finishTransfer(task: URLSessionTask, transfer: ActiveTransfer, result: Result<URL, Error>) {
        lock.lock()
        let removed = transfersByTaskId.removeValue(forKey: task.taskIdentifier)
        if transfersByDownloadId[transfer.downloadId] === transfer {
            transfersByDownloadId.removeValue(forKey: transfer.downloadId)
        }
        lock.unlock()
        guard removed != nil else { return }
        transfer.onCompletion(result)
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
    private func endBackgroundTaskIfNeeded() {
        let taskId = backgroundTaskId
        if taskId != .invalid {
            backgroundTaskId = .invalid
            UIApplication.shared.endBackgroundTask(taskId)
        }
    }
    #endif
}
