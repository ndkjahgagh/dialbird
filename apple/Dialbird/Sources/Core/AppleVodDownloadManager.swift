import Foundation
import Network
import UIKit
import DialbirdCore

/// Platform download host for offline VOD & Plex downloads.
///
/// - On iOS/iPadOS, stores downloads in `Application Support/Dialbird/Downloads` (excluded from iCloud backup).
/// - On tvOS, stores downloads in `.cachesDirectory/Dialbird/Downloads` because tvOS reserves persistent
///   application support storage; exposes `isTvCacheOnly` so the UI surfaces a clear cache-eviction notice.
final class AppleVodDownloadManager: NSObject, VodDownloadPlatformHost, @unchecked Sendable {
    enum TransferError: Error, LocalizedError {
        case invalidPath

        var errorDescription: String? {
            switch self {
            case .invalidPath: return "Download path escaped downloads directory."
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
    private var maxOfflineStorageBytesProvider: (() -> Int64)?
    private let pathMonitor = NWPathMonitor()
    private let pathMonitorQueue = DispatchQueue(label: "com.dialbird.vod.netmonitor")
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
        defer { lock.unlock() }
        return isUnmeteredWifiOrEthernet
    }

    func maxOfflineStorageBytes() -> Int64 {
        lock.lock()
        let provider = maxOfflineStorageBytesProvider
        lock.unlock()
        if let provider {
            return max(0, provider())
        }
        let defaults = UserDefaults(suiteName: AppModel.appGroupId) ?? .standard
        if defaults.object(forKey: "plex_offline_max_storage_gb") != nil {
            return Int64(max(0, defaults.integer(forKey: "plex_offline_max_storage_gb"))) * 1_073_741_824
        }
        return Int64(max(0, defaults.integer(forKey: "offline_max_storage_gb"))) * 1_073_741_824
    }

    // MARK: - Plex Offline Downloads (Original, QSV Transcoded, Sidecars, Markers & Smart Next-N)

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
        var isHearingImpaired: Bool? = nil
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
                isForced: $0.isForced,
                isHearingImpaired: $0.isHearingImpaired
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
                isForced: $0.isForced,
                isHearingImpaired: $0.isHearingImpaired ?? false
            )
        }
    }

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

    // MARK: - Safe File Path Validation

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
