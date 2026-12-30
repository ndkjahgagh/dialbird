import Foundation
import UniformTypeIdentifiers
import DialbirdCore

/// Manages user-granted read-only security-scoped bookmarks and balanced resource access lifetimes
/// for Apple Local Media playback and indexing (G01).
///
/// - On iOS/iPadOS (`#if !os(tvOS)`): creates/resolves persistent security-scoped bookmarks,
///   refreshes stale bookmarks atomically, balances `startAccessingSecurityScopedResource()` /
///   `stopAccessingSecurityScopedResource()`, and registers granted roots/single files with `AppleStreamSecurity`.
/// - On tvOS (`#if os(tvOS)`): folder/file pickers are unavailable (`supportsFolderPicker == false`);
///   only app-container local media directories are accessible.
final class AppleLocalMediaBookmarkManager: @unchecked Sendable {
    static let bookmarkRefPrefix = "apple-bookmark://"
    private static let bookmarksDefaultsKey = "dialbird.local_media.bookmarks.v1"
    private static let scopesDefaultsKey = "dialbird.local_media.bookmark_scopes.v1"
    private static let deviceIdDefaultsKey = "dialbird.local_media.device_id.v1"

    private let defaults: UserDefaults
    private let lock = NSLock()
    private var playbackLeases: [String: (url: URL, scoped: Bool)] = [:]

    let deviceId: String

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
        if let existing = defaults.string(forKey: Self.deviceIdDefaultsKey), !existing.isEmpty {
            self.deviceId = existing
        } else {
            let created = "apple-\(UUID().uuidString.lowercased())"
            defaults.set(created, forKey: Self.deviceIdDefaultsKey)
            self.deviceId = created
        }
    }

    deinit {
        releaseAllPlaybackLeases()
    }

    /// Re-registers persisted user-granted bookmarks with `AppleStreamSecurity` on launch so previously
    /// indexed roots remain authorized for playback without re-prompting.
    func restorePersistedSecurityGrants() {
        let map = loadBookmarkMap()
        let scopes = loadScopeMap()
        for (ref, _) in map {
            guard let resolved = resolveURL(forRef: ref) else { continue }
            let isDir = scopes[ref] != LocalMediaRootEntity.companion.SCOPE_SINGLE_FILE
            if isDir {
                AppleStreamSecurity.registerGrantedLocalMediaRoot(id: ref, url: resolved.url)
            } else {
                AppleStreamSecurity.registerGrantedLocalMediaFile(id: ref, url: resolved.url)
            }
        }
    }

    /// Persists a read-only bookmark for a user-picked URL from SwiftUI `.fileImporter` and registers
    /// it with `AppleStreamSecurity` (`allowedRoots` for directories; exact file grant for single files).
    func registerUserPickedURL(_ url: URL, isDirectory: Bool) throws -> (platformAccessRef: String, displayName: String) {
        #if !os(tvOS)
        let started = url.startAccessingSecurityScopedResource()
        defer {
            if started { url.stopAccessingSecurityScopedResource() }
        }
        let bookmarkData = try url.bookmarkData(
            options: .minimalBookmark,
            includingResourceValuesForKeys: nil,
            relativeTo: nil
        )
        let id = UUID().uuidString.lowercased()
        let ref = Self.bookmarkRefPrefix + id
        saveBookmarkData(bookmarkData, isDirectory: isDirectory, forRef: ref)
        if isDirectory {
            AppleStreamSecurity.registerGrantedLocalMediaRoot(id: ref, url: url)
        } else {
            AppleStreamSecurity.registerGrantedLocalMediaFile(id: ref, url: url)
        }
        let displayName = url.lastPathComponent.trimmingCharacters(in: .whitespacesAndNewlines)
        return (ref, displayName.isEmpty ? "Local Media" : displayName)
        #else
        let ref = url.absoluteString
        if isDirectory {
            AppleStreamSecurity.registerGrantedLocalMediaRoot(id: ref, url: url)
        } else {
            AppleStreamSecurity.registerGrantedLocalMediaFile(id: ref, url: url)
        }
        let displayName = url.lastPathComponent.trimmingCharacters(in: .whitespacesAndNewlines)
        return (ref, displayName.isEmpty ? "Local Media" : displayName)
        #endif
    }

    /// Removes persisted bookmark metadata and revokes playback grants without touching user files on disk.
    func forgetBookmark(ref: String) {
        releasePlaybackLease(forRef: ref)
        AppleStreamSecurity.unregisterGrantedLocalMediaRoot(id: ref)
        AppleStreamSecurity.unregisterGrantedLocalMediaFile(id: ref)
        lock.lock()
        var map = (defaults.dictionary(forKey: Self.bookmarksDefaultsKey) as? [String: String]) ?? [:]
        map.removeValue(forKey: ref)
        defaults.set(map, forKey: Self.bookmarksDefaultsKey)
        var scopes = (defaults.dictionary(forKey: Self.scopesDefaultsKey) as? [String: String]) ?? [:]
        scopes.removeValue(forKey: ref)
        defaults.set(scopes, forKey: Self.scopesDefaultsKey)
        lock.unlock()
    }

    /// Acquires balanced security-scoped access for the duration of `body` (e.g., probing, scanning, fingerprinting).
    func withScopedAccess<T>(ref: String, _ body: (URL) throws -> T) rethrows -> T? {
        guard let resolved = resolveURL(forRef: ref) else { return nil }
        #if !os(tvOS)
        let started = resolved.url.startAccessingSecurityScopedResource()
        defer {
            if started { resolved.url.stopAccessingSecurityScopedResource() }
        }
        #endif
        return try body(resolved.url)
    }

    /// Retains a balanced security-scoped resource access lease for active playback of `ref`
    /// and ensures `AppleStreamSecurity` authorizes the resolved URL.
    func acquirePlaybackURL(forRef ref: String, isDirectory: Bool) -> URL? {
        guard let resolved = resolveURL(forRef: ref) else { return nil }
        let url = resolved.url
        if isDirectory {
            AppleStreamSecurity.registerGrantedLocalMediaRoot(id: ref, url: url)
        } else {
            AppleStreamSecurity.registerGrantedLocalMediaFile(id: ref, url: url)
        }
        lock.lock()
        if let existing = playbackLeases[ref] {
            let same = existing.url.standardizedFileURL.path == url.standardizedFileURL.path
            if same {
                lock.unlock()
                return existing.url
            }
            playbackLeases.removeValue(forKey: ref)
            lock.unlock()
            #if !os(tvOS)
            if existing.scoped { existing.url.stopAccessingSecurityScopedResource() }
            #endif
        } else {
            lock.unlock()
        }
        #if !os(tvOS)
        let scoped = url.startAccessingSecurityScopedResource()
        #else
        let scoped = false
        #endif
        lock.lock()
        playbackLeases[ref] = (url: url, scoped: scoped)
        lock.unlock()
        return url
    }

    func releasePlaybackLease(forRef ref: String) {
        lock.lock()
        let existing = playbackLeases.removeValue(forKey: ref)
        lock.unlock()
        #if !os(tvOS)
        if let existing, existing.scoped {
            existing.url.stopAccessingSecurityScopedResource()
        }
        #else
        _ = existing
        #endif
    }

    func releaseAllPlaybackLeases() {
        lock.lock()
        let all = Array(playbackLeases.values)
        playbackLeases.removeAll()
        lock.unlock()
        #if !os(tvOS)
        for lease in all where lease.scoped {
            lease.url.stopAccessingSecurityScopedResource()
        }
        #else
        _ = all
        #endif
    }

    func resolveURL(forRef ref: String) -> (url: URL, isDirectory: Bool)? {
        let trimmed = ref.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }

        if trimmed.hasPrefix(Self.bookmarkRefPrefix) {
            #if !os(tvOS)
            guard let b64 = loadBookmarkMap()[trimmed],
                  let data = Data(base64Encoded: b64) else {
                return nil
            }
            var isStale = false
            guard let url = try? URL(
                resolvingBookmarkData: data,
                options: [],
                relativeTo: nil,
                bookmarkDataIsStale: &isStale
            ) else {
                return nil
            }
            let isDir = loadScopeMap()[trimmed] != LocalMediaRootEntity.companion.SCOPE_SINGLE_FILE
            if isStale {
                let started = url.startAccessingSecurityScopedResource()
                if let refreshed = try? url.bookmarkData(
                    options: .minimalBookmark,
                    includingResourceValuesForKeys: nil,
                    relativeTo: nil
                ) {
                    saveBookmarkData(refreshed, isDirectory: isDir, forRef: trimmed)
                }
                if started { url.stopAccessingSecurityScopedResource() }
            }
            return (url, isDir)
            #else
            return nil
            #endif
        }

        // Plain file:// URL or filesystem path (used on tvOS app container and in unit tests).
        let candidateUrl: URL
        if trimmed.hasPrefix("file://"), let parsed = URL(string: trimmed) {
            candidateUrl = parsed
        } else if trimmed.hasPrefix("/") {
            candidateUrl = URL(fileURLWithPath: trimmed)
        } else {
            return nil
        }
        var isDirFlag: ObjCBool = false
        let exists = FileManager.default.fileExists(atPath: candidateUrl.path, isDirectory: &isDirFlag)
        return (candidateUrl, exists ? isDirFlag.boolValue : false)
    }

    /// Stable volume identity distinct from mount path / drive letter so swapping external drives is detected.
    static func volumeIdentifier(for url: URL) -> String {
        let values = try? url.resourceValues(forKeys: [.volumeUUIDStringKey, .volumeIdentifierKey, .volumeNameKey])
        if let uuid = values?.volumeUUIDString?.trimmingCharacters(in: .whitespacesAndNewlines), !uuid.isEmpty {
            return "uuid:\(uuid.lowercased())"
        }
        if let id = values?.volumeIdentifier {
            return "vol:\(String(describing: id))"
        }
        if let name = values?.volumeName?.trimmingCharacters(in: .whitespacesAndNewlines), !name.isEmpty {
            return "name:\(name.lowercased())"
        }
        return ""
    }

    static func fileIdentifier(for url: URL) -> String {
        let values = try? url.resourceValues(forKeys: [.fileResourceIdentifierKey])
        if let id = values?.fileResourceIdentifier {
            return String(describing: id)
        }
        return ""
    }

    static func resolveSafeChildURL(rootURL: URL, relativePath: String) -> URL? {
        let clean = relativePath.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty,
              !clean.hasPrefix("/"),
              !clean.contains("\\"),
              !AppleStreamSecurity.containsLineBreakOrNull(clean) else {
            return nil
        }
        let segments = clean.split(separator: "/").map(String.init)
        guard !segments.isEmpty, !segments.contains(".."), !segments.contains(".") else {
            return nil
        }
        var candidate = rootURL
        for seg in segments {
            candidate.appendPathComponent(seg, isDirectory: false)
        }
        let rootResolved = rootURL.resolvingSymlinksInPath().standardizedFileURL.path
        let childResolved = candidate.resolvingSymlinksInPath().standardizedFileURL.path
        let prefix = rootResolved.hasSuffix("/") ? rootResolved : "\(rootResolved)/"
        guard childResolved.hasPrefix(prefix) else { return nil }
        return candidate
    }

    static func computeFingerprint(for fileURL: URL) -> String {
        guard let handle = try? FileHandle(forReadingFrom: fileURL) else { return "" }
        defer { try? handle.close() }
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: fileURL.path),
              let sizeNum = attrs[.size] as? NSNumber else {
            return ""
        }
        let sizeBytes = sizeNum.int64Value
        guard sizeBytes >= 0 else { return "" }
        let sampleSize = Int(LocalMediaFingerprinter.shared.SAMPLE_WINDOW_BYTES)
        let headCount = min(Int(clamping: sizeBytes), sampleSize)
        let headData: Data
        if headCount > 0 {
            headData = (try? handle.read(upToCount: headCount)) ?? Data()
        } else {
            headData = Data()
        }
        let tailData: Data
        if sizeBytes > Int64(sampleSize) {
            let tailOffset = UInt64(max(0, sizeBytes - Int64(sampleSize)))
            if (try? handle.seek(toOffset: tailOffset)) != nil {
                tailData = (try? handle.read(upToCount: sampleSize)) ?? Data()
            } else {
                tailData = Data()
            }
        } else {
            tailData = headData
        }
        return LocalMediaFingerprinter.shared.buildFingerprint(
            sizeBytes: sizeBytes,
            headBytes: headData.toKotlinByteArray(),
            tailBytes: tailData.toKotlinByteArray()
        )
    }

    private func loadBookmarkMap() -> [String: String] {
        lock.lock()
        defer { lock.unlock() }
        return (defaults.dictionary(forKey: Self.bookmarksDefaultsKey) as? [String: String]) ?? [:]
    }

    private func loadScopeMap() -> [String: String] {
        lock.lock()
        defer { lock.unlock() }
        return (defaults.dictionary(forKey: Self.scopesDefaultsKey) as? [String: String]) ?? [:]
    }

    private func saveBookmarkData(_ data: Data, isDirectory: Bool, forRef ref: String) {
        lock.lock()
        var map = (defaults.dictionary(forKey: Self.bookmarksDefaultsKey) as? [String: String]) ?? [:]
        map[ref] = data.base64EncodedString()
        defaults.set(map, forKey: Self.bookmarksDefaultsKey)
        var scopes = (defaults.dictionary(forKey: Self.scopesDefaultsKey) as? [String: String]) ?? [:]
        scopes[ref] = isDirectory
            ? LocalMediaRootEntity.companion.SCOPE_DIRECTORY
            : LocalMediaRootEntity.companion.SCOPE_SINGLE_FILE
        defaults.set(scopes, forKey: Self.scopesDefaultsKey)
        lock.unlock()
    }
}

/// Strictly read-only Apple implementation of KMP `LocalMediaPlatformFs` (G01).
final class AppleLocalMediaFs: NSObject, LocalMediaPlatformFs, @unchecked Sendable {
    private let bookmarks: AppleLocalMediaBookmarkManager
    private let workQueue = DispatchQueue(label: "com.dialbird.localmedia.fs", qos: .userInitiated)

    init(bookmarks: AppleLocalMediaBookmarkManager) {
        self.bookmarks = bookmarks
        super.init()
    }

    var deviceId: String { bookmarks.deviceId }

    func __probeRoot(
        platformAccessRef: String,
        scope: LocalRootScope,
        completionHandler: @escaping (LocalRootProbeResult?, Error?) -> Void
    ) {
        let mgr = bookmarks
        workQueue.async {
            let result: LocalRootProbeResult = mgr.withScopedAccess(ref: platformAccessRef) { url in
                var isDir: ObjCBool = false
                let exists = FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir)
                guard exists else {
                    return LocalRootProbeResult(
                        permissionStatus: .disconnected,
                        volumeId: "",
                        displayName: url.lastPathComponent
                    )
                }
                if scope == .directory && !isDir.boolValue {
                    return LocalRootProbeResult(
                        permissionStatus: .disconnected,
                        volumeId: "",
                        displayName: url.lastPathComponent
                    )
                }
                guard FileManager.default.isReadableFile(atPath: url.path) else {
                    return LocalRootProbeResult(
                        permissionStatus: .revoked,
                        volumeId: "",
                        displayName: url.lastPathComponent
                    )
                }
                return LocalRootProbeResult(
                    permissionStatus: .granted,
                    volumeId: AppleLocalMediaBookmarkManager.volumeIdentifier(for: url),
                    displayName: url.lastPathComponent
                )
            } ?? LocalRootProbeResult(permissionStatus: .disconnected, volumeId: "", displayName: "")
            completionHandler(result, nil)
        }
    }

    func __enumerateDirectoryBatches(
        platformAccessRef: String,
        batchSize: Int32,
        onBatch: KotlinSuspendFunction1,
        completionHandler: @escaping (Error?) -> Void
    ) {
        let mgr = bookmarks
        let cap = max(1, Int(batchSize))
        workQueue.async {
            var batchError: Error?
            _ = mgr.withScopedAccess(ref: platformAccessRef) { rootURL in
                let rootResolved = rootURL.resolvingSymlinksInPath().standardizedFileURL.path
                let rootPrefix = rootResolved.hasSuffix("/") ? rootResolved : "\(rootResolved)/"
                let keys: [URLResourceKey] = [
                    .isDirectoryKey,
                    .fileSizeKey,
                    .contentModificationDateKey,
                    .isReadableKey,
                    .fileResourceIdentifierKey,
                    .contentTypeKey,
                ]
                var pendingBatch: [LocalMediaFsEntry] = []
                pendingBatch.reserveCapacity(cap)

                func flushBatch() -> Bool {
                    guard !pendingBatch.isEmpty else { return true }
                    let toSend = pendingBatch
                    pendingBatch.removeAll(keepingCapacity: true)
                    let sem = DispatchSemaphore(value: 0)
                    var callbackErr: Error?
                    onBatch.invoke(p1: toSend) { _, err in
                        callbackErr = err
                        sem.signal()
                    }
                    sem.wait()
                    if let callbackErr {
                        batchError = callbackErr
                        return false
                    }
                    return true
                }

                let enumerator = FileManager.default.enumerator(
                    at: rootURL,
                    includingPropertiesForKeys: keys,
                    options: [.skipsHiddenFiles, .skipsPackageDescendants]
                ) { failedURL, err in
                    let failedResolved = failedURL.resolvingSymlinksInPath().standardizedFileURL.path
                    let rel = failedResolved.hasPrefix(rootPrefix)
                        ? String(failedResolved.dropFirst(rootPrefix.count))
                        : failedURL.lastPathComponent
                    pendingBatch.append(
                        LocalMediaFsEntry(
                            providerFileId: "",
                            relativePath: rel,
                            fileName: failedURL.lastPathComponent,
                            isDirectory: true,
                            sizeBytes: 0,
                            modifiedEpochMs: 0,
                            mimeType: "",
                            accessible: false,
                            inaccessibleReason: err.localizedDescription
                        )
                    )
                    return true
                }

                while let item = enumerator?.nextObject() as? URL {
                    if batchError != nil { break }
                    let itemResolved = item.resolvingSymlinksInPath().standardizedFileURL.path
                    guard itemResolved.hasPrefix(rootPrefix) else { continue }
                    let rel = String(itemResolved.dropFirst(rootPrefix.count))
                    guard !rel.isEmpty else { continue }
                    let vals = try? item.resourceValues(forKeys: Set(keys))
                    let isDir = vals?.isDirectory ?? false
                    let readable = vals?.isReadable ?? FileManager.default.isReadableFile(atPath: item.path)
                    let size = Int64(vals?.fileSize ?? 0)
                    let modMs = Int64(((vals?.contentModificationDate?.timeIntervalSince1970) ?? 0) * 1000.0)
                    let mime = vals?.contentType?.preferredMIMEType ?? ""
                    let fileId = vals?.fileResourceIdentifier.map { String(describing: $0) } ?? ""
                    pendingBatch.append(
                        LocalMediaFsEntry(
                            providerFileId: fileId,
                            relativePath: rel,
                            fileName: item.lastPathComponent,
                            isDirectory: isDir,
                            sizeBytes: size,
                            modifiedEpochMs: modMs,
                            mimeType: mime,
                            accessible: readable,
                            inaccessibleReason: readable ? "" : "Permission denied"
                        )
                    )
                    if pendingBatch.count >= cap {
                        if !flushBatch() { break }
                    }
                }
                if batchError == nil {
                    _ = flushBatch()
                }
            }
            completionHandler(batchError)
        }
    }

    func __inspectSingleFile(
        platformAccessRef: String,
        completionHandler: @escaping (LocalMediaFsEntry?, Error?) -> Void
    ) {
        let mgr = bookmarks
        workQueue.async {
            let entry: LocalMediaFsEntry? = mgr.withScopedAccess(ref: platformAccessRef) { url in
                var isDir: ObjCBool = false
                guard FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir),
                      !isDir.boolValue else {
                    return nil
                }
                let vals = try? url.resourceValues(forKeys: [
                    .fileSizeKey, .contentModificationDateKey, .isReadableKey,
                    .fileResourceIdentifierKey, .contentTypeKey,
                ])
                let readable = vals?.isReadable ?? FileManager.default.isReadableFile(atPath: url.path)
                let size = Int64(vals?.fileSize ?? 0)
                let modMs = Int64(((vals?.contentModificationDate?.timeIntervalSince1970) ?? 0) * 1000.0)
                let mime = vals?.contentType?.preferredMIMEType ?? ""
                let fileId = vals?.fileResourceIdentifier.map { String(describing: $0) } ?? ""
                return LocalMediaFsEntry(
                    providerFileId: fileId,
                    relativePath: url.lastPathComponent,
                    fileName: url.lastPathComponent,
                    isDirectory: false,
                    sizeBytes: size,
                    modifiedEpochMs: modMs,
                    mimeType: mime,
                    accessible: readable,
                    inaccessibleReason: readable ? "" : "Permission denied"
                )
            } ?? nil
            completionHandler(entry, nil)
        }
    }

    func __computeLightweightFingerprint(
        platformAccessRef: String,
        relativePath: String,
        providerFileId: String,
        sizeBytes: Int64,
        completionHandler: @escaping (String?, Error?) -> Void
    ) {
        _ = (providerFileId, sizeBytes)
        let mgr = bookmarks
        workQueue.async {
            let fp: String = mgr.withScopedAccess(ref: platformAccessRef) { rootURL in
                var isDir: ObjCBool = false
                let exists = FileManager.default.fileExists(atPath: rootURL.path, isDirectory: &isDir)
                guard exists else { return "" }
                let targetURL: URL
                if isDir.boolValue {
                    guard let child = AppleLocalMediaBookmarkManager.resolveSafeChildURL(
                        rootURL: rootURL,
                        relativePath: relativePath
                    ) else {
                        return ""
                    }
                    targetURL = child
                } else {
                    targetURL = rootURL
                }
                return AppleLocalMediaBookmarkManager.computeFingerprint(for: targetURL)
            } ?? ""
            completionHandler(fp, nil)
        }
    }

    func resolvePlayableUri(rootAccessRef: String, asset: LocalMediaAssetEntity) -> String? {
        guard let resolved = bookmarks.resolveURL(forRef: rootAccessRef) else { return nil }
        guard let rootURL = bookmarks.acquirePlaybackURL(forRef: rootAccessRef, isDirectory: resolved.isDirectory) else {
            return nil
        }
        let targetURL: URL
        if resolved.isDirectory {
            guard let child = AppleLocalMediaBookmarkManager.resolveSafeChildURL(
                rootURL: rootURL,
                relativePath: asset.relativePath
            ) else {
                return nil
            }
            targetURL = child
        } else {
            targetURL = rootURL
        }
        guard FileManager.default.isReadableFile(atPath: targetURL.path),
              AppleStreamSecurity.isAllowedLocalMediaFileURL(targetURL) else {
            return nil
        }
        return targetURL.absoluteString
    }
}

/// Apple implementation of KMP `LocalMediaPlatform` (G01).
final class AppleLocalMediaPlatform: NSObject, LocalMediaPlatform, @unchecked Sendable {
    let bookmarkManager: AppleLocalMediaBookmarkManager
    private let fs: AppleLocalMediaFs

    init(bookmarkManager: AppleLocalMediaBookmarkManager = AppleLocalMediaBookmarkManager()) {
        self.bookmarkManager = bookmarkManager
        self.fs = AppleLocalMediaFs(bookmarks: bookmarkManager)
        super.init()
    }

    var platformFs: LocalMediaPlatformFs { fs }

    #if os(tvOS)
    var supportsFolderPicker: Bool { false }
    var supportsSingleFilePicker: Bool { false }
    #else
    var supportsFolderPicker: Bool { true }
    var supportsSingleFilePicker: Bool { true }
    #endif

    func __pickFolder(completionHandler: @escaping (PickedLocalMediaRef?, Error?) -> Void) {
        // SwiftUI `.fileImporter` drives interactive folder selection on iOS/iPadOS and invokes `addLocalMediaRoot(url:)`.
        completionHandler(nil, nil)
    }

    func __pickSingleFile(completionHandler: @escaping (PickedLocalMediaRef?, Error?) -> Void) {
        // SwiftUI `.fileImporter` drives interactive file selection on iOS/iPadOS and invokes `openLocalMediaSingleFile(url:)`.
        completionHandler(nil, nil)
    }
}
