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
    private var retiredLeases: Set<String> = []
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
    func restorePersistedSecurityGrants(ownedRefs: Set<String>) {
        #if !os(tvOS)
        lock.lock()
        defer { lock.unlock() }
        var map = (defaults.dictionary(forKey: Self.bookmarksDefaultsKey) as? [String: String]) ?? [:]
        let scopes = (defaults.dictionary(forKey: Self.scopesDefaultsKey) as? [String: String]) ?? [:]
        var changed = false
        for (ref, encoded) in map where ownedRefs.contains(ref) {
            guard let resolved = Self.resolveBookmark(encoded) else { continue }
            if let refreshed = resolved.refreshed {
                map[ref] = refreshed.base64EncodedString()
                changed = true
            }
            if scopes[ref] == LocalMediaRootEntity.companion.SCOPE_SINGLE_FILE {
                AppleStreamSecurity.registerGrantedLocalMediaFile(id: ref, url: resolved.url)
            } else {
                AppleStreamSecurity.registerGrantedLocalMediaRoot(id: ref, url: resolved.url)
            }
        }
        if changed { defaults.set(map, forKey: Self.bookmarksDefaultsKey) }
        #endif
    }

    #if !os(tvOS)
    private static func resolveBookmark(_ encoded: String) -> (url: URL, refreshed: Data?)? {
        guard let data = Data(base64Encoded: encoded) else { return nil }
        var stale = false
        guard let url = try? URL(
            resolvingBookmarkData: data, options: [], relativeTo: nil, bookmarkDataIsStale: &stale
        ) else { return nil }
        guard stale else { return (url, nil) }
        let started = url.startAccessingSecurityScopedResource()
        defer { if started { url.stopAccessingSecurityScopedResource() } }
        return (url, try? url.bookmarkData(
            options: .minimalBookmark, includingResourceValuesForKeys: nil, relativeTo: nil
        ))
    }
    #endif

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

    /// A failed or cancelled mutation can leave either reference in the catalog.
    func retireUnused(_ candidates: Set<String>, ownedRefs: [String], playing: Bool) {
        for ref in candidates.subtracting(ownedRefs) {
            forgetBookmark(ref: ref)
            if !playing { releasePlaybackLease(forRef: ref) }
        }
    }

    /// Removes persisted bookmark metadata and revokes playback grants without touching user files on disk.
    func forgetBookmark(ref: String) {
        lock.lock()
        if playbackLeases[ref] != nil {
            // The bookmark is no longer durable, but a playing item still owns the live grant.
            retiredLeases.insert(ref)
        } else {
            Self.revokeGrant(ref)
        }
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
        lock.lock()
        defer { lock.unlock() }
        // Resolution can overlap a successful forget. Never regrant an already retired reference.
        if ref.hasPrefix(Self.bookmarkRefPrefix),
           (defaults.dictionary(forKey: Self.bookmarksDefaultsKey) ?? [:])[ref] == nil { return nil }
        if let existing = playbackLeases[ref] {
            if existing.url.standardizedFileURL.path == url.standardizedFileURL.path { return existing.url }
            #if !os(tvOS)
            if existing.scoped { existing.url.stopAccessingSecurityScopedResource() }
            #endif
        }
        #if !os(tvOS)
        let scoped = url.startAccessingSecurityScopedResource()
        #else
        let scoped = false
        #endif
        if isDirectory {
            AppleStreamSecurity.registerGrantedLocalMediaRoot(id: ref, url: url)
        } else {
            AppleStreamSecurity.registerGrantedLocalMediaFile(id: ref, url: url)
        }
        playbackLeases[ref] = (url: url, scoped: scoped)
        return url
    }

    private static func revokeGrant(_ ref: String) {
        AppleStreamSecurity.unregisterGrantedLocalMediaRoot(id: ref)
        AppleStreamSecurity.unregisterGrantedLocalMediaFile(id: ref)
    }

    func releasePlaybackLease(forRef ref: String) {
        lock.lock()
        let existing = playbackLeases.removeValue(forKey: ref)
        if retiredLeases.remove(ref) != nil { Self.revokeGrant(ref) }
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
        retiredLeases.forEach(Self.revokeGrant)
        retiredLeases.removeAll()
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
                  let resolved = Self.resolveBookmark(b64) else { return nil }
            let isDir = loadScopeMap()[trimmed] != LocalMediaRootEntity.companion.SCOPE_SINGLE_FILE
            if let data = resolved.refreshed {
                saveBookmarkData(data, isDirectory: isDir, forRef: trimmed, replacing: b64)
            }
            return (resolved.url, isDir)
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
        return fingerprint(
            sizeBytes: sizeNum.int64Value,
            read: { try handle.read(upToCount: $0) },
            seek: { try handle.seek(toOffset: $0) }
        )
    }

    static func fingerprint(
        sizeBytes: Int64, read: (Int) throws -> Data?, seek: (UInt64) throws -> Void
    ) -> String {
        guard sizeBytes >= 0 else { return "" }
        let sampleSize = Int(LocalMediaFingerprinter.shared.SAMPLE_WINDOW_BYTES)
        func sample(_ count: Int) throws -> Data? {
            var bytes = Data()
            while bytes.count < count {
                guard let chunk = try read(count - bytes.count), !chunk.isEmpty else { return nil }
                bytes.append(chunk)
            }
            return bytes
        }
        guard let headData = try? sample(min(Int(clamping: sizeBytes), sampleSize)) else { return "" }
        let tailData: Data
        if sizeBytes > Int64(sampleSize) {
            do {
                try seek(UInt64(sizeBytes - Int64(sampleSize)))
                guard let tail = try sample(sampleSize) else { return "" }
                tailData = tail
            } catch { return "" }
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

    private func saveBookmarkData(_ data: Data, isDirectory: Bool, forRef ref: String, replacing old: String? = nil) {
        lock.lock()
        var map = (defaults.dictionary(forKey: Self.bookmarksDefaultsKey) as? [String: String]) ?? [:]
        if let old, map[ref] != old {
            lock.unlock()
            return
        }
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

/// Strictly read-only Apple implementation of KMP `AppleLocalMediaDelegate` (G01).
final class AppleLocalMediaPlatform: NSObject, AppleLocalMediaDelegate, @unchecked Sendable {
    let bookmarkManager: AppleLocalMediaBookmarkManager

    init(bookmarkManager: AppleLocalMediaBookmarkManager = AppleLocalMediaBookmarkManager()) {
        self.bookmarkManager = bookmarkManager
        super.init()
    }

    var deviceId: String { bookmarkManager.deviceId }

    #if os(tvOS)
    var supportsFolderPicker: Bool { false }
    var supportsSingleFilePicker: Bool { false }
    #else
    var supportsFolderPicker: Bool { true }
    var supportsSingleFilePicker: Bool { true }
    #endif

    func probeRoot(platformAccessRef: String, scope: LocalRootScope) -> LocalRootProbeResult {
        bookmarkManager.withScopedAccess(ref: platformAccessRef) { url in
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
    }

    func openDirectory(platformAccessRef: String) -> AppleLocalMediaDirectoryCursor? {
        guard let resolved = bookmarkManager.resolveURL(forRef: platformAccessRef), resolved.isDirectory else {
            return nil
        }
        return LocalMediaDirectoryCursor(root: resolved.url)
    }

    func inspectSingleFile(platformAccessRef: String) -> LocalMediaFsEntry? {
        bookmarkManager.withScopedAccess(ref: platformAccessRef) { url in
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
    }

    func computeLightweightFingerprint(
        platformAccessRef: String,
        relativePath: String,
        providerFileId: String,
        sizeBytes: Int64
    ) -> String {
        _ = (providerFileId, sizeBytes)
        return bookmarkManager.withScopedAccess(ref: platformAccessRef) { rootURL in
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
    }

    func resolvePlayableUri(rootAccessRef: String, asset: LocalMediaAssetEntity) -> String? {
        guard let resolved = bookmarkManager.resolveURL(forRef: rootAccessRef) else { return nil }
        guard let rootURL = bookmarkManager.acquirePlaybackURL(forRef: rootAccessRef, isDirectory: resolved.isDirectory) else {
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

/// Used serially by the Kotlin scanner. The scope lasts only until completion or cancellation.
final class LocalMediaDirectoryCursor: NSObject, AppleLocalMediaDirectoryCursor {
    private static let keys: Set<URLResourceKey> = [
        .isDirectoryKey, .fileSizeKey, .contentModificationDateKey,
        .isReadableKey, .fileResourceIdentifierKey, .contentTypeKey
    ]
    private let root: URL
    private var enumerator: FileManager.DirectoryEnumerator?
    private var scoped = false
    private var failed = false
    private var rootPrefix = ""

    init?(root: URL) {
        self.root = root
        super.init()
        #if !os(tvOS)
        scoped = root.startAccessingSecurityScopedResource()
        #endif
        guard rootIsAvailable else { return nil }
        let path = root.resolvingSymlinksInPath().standardizedFileURL.path
        rootPrefix = path.hasSuffix("/") ? path : path + "/"
        enumerator = FileManager.default.enumerator(
            at: root, includingPropertiesForKeys: Array(Self.keys),
            options: [.skipsHiddenFiles, .skipsPackageDescendants]
        ) { [weak self] _, _ in
            self?.failed = true
            return false
        }
        guard enumerator != nil, !failed else { return nil }
    }

    private var rootIsAvailable: Bool {
        var directory: ObjCBool = false
        return FileManager.default.fileExists(atPath: root.path, isDirectory: &directory)
            && directory.boolValue && FileManager.default.isReadableFile(atPath: root.path)
    }

    func readBatch(limit: Int32) -> [LocalMediaFsEntry]? {
        guard let enumerator, !failed, limit > 0 else { return nil }
        var entries: [LocalMediaFsEntry] = []
        while entries.count < Int(limit) {
            guard let value = enumerator.nextObject() else {
                return !failed && rootIsAvailable ? entries : nil
            }
            guard !failed, let item = value as? URL else { return nil }
            let path = item.resolvingSymlinksInPath().standardizedFileURL.path
            guard path.hasPrefix(rootPrefix), path.count > rootPrefix.count else { continue }
            guard let attrs = try? item.resourceValues(forKeys: Self.keys),
                  let isDirectory = attrs.isDirectory else { return nil }
            let readable = attrs.isReadable ?? FileManager.default.isReadableFile(atPath: item.path)
            if isDirectory && !readable { return nil }
            entries.append(LocalMediaFsEntry(
                providerFileId: attrs.fileResourceIdentifier.map { String(describing: $0) } ?? "",
                relativePath: String(path.dropFirst(rootPrefix.count)),
                fileName: item.lastPathComponent,
                isDirectory: isDirectory,
                sizeBytes: Int64(attrs.fileSize ?? 0),
                modifiedEpochMs: Int64((attrs.contentModificationDate?.timeIntervalSince1970 ?? 0) * 1000),
                mimeType: attrs.contentType?.preferredMIMEType ?? "",
                accessible: readable,
                inaccessibleReason: readable ? "" : "Permission denied"
            ))
        }
        return entries
    }

    func close() {
        enumerator = nil
        #if !os(tvOS)
        if scoped { root.stopAccessingSecurityScopedResource() }
        #endif
        scoped = false
    }

    deinit { close() }
}
