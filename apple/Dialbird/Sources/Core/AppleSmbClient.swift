import Foundation
import DialbirdCore
#if canImport(AMSMB2)
import AMSMB2
#endif

/// Native iOS/iPadOS/tvOS SMBv2/3 recording & index storage bridge backed by AMSMB2.
/// Registered into `:core-data` via `AppleSmbBridge.shared.register(delegate:)`.
final class AppleSmbClient: NSObject, AppleSmbDelegate {
    static let shared = AppleSmbClient()

    private override init() {
        super.init()
    }

    func register() {
        AppleSmbBridge.shared.register(delegate: self)
    }

    func testConnection(config: SmbDvrConfig) -> SmbTestResult {
        #if canImport(AMSMB2)
        return runSync {
            do {
                let (client, share) = try self.makeClient(config: config)
                try await client.connectShare(name: share)
                let cleanSubdir = Self.cleanSubdir(config.subdir)
                if !cleanSubdir.isEmpty {
                    try await self.ensureDirectory(client: client, path: cleanSubdir)
                }
                // Check write/read/delete probe if user entered subdir cleanly.
                let probeName = cleanSubdir.isEmpty
                    ? ".dialbird_probe_\(UUID().uuidString.prefix(8))"
                    : "\(cleanSubdir)/.dialbird_probe_\(UUID().uuidString.prefix(8))"
                try await client.write(data: Data("dialbird-ok".utf8), toPath: probeName, progress: { _ in true })
                try? await client.removeItem(atPath: probeName)
                return AppleResultFactories.shared.smbTestResult(
                    ok: true,
                    encrypted: !config.allowUnencryptedSmb2Fallback,
                    detail: "",
                    errorCode: nil
                )
            } catch {
                let mapped = Self.mapSmbError(error)
                return AppleResultFactories.shared.smbTestResult(
                    ok: false,
                    encrypted: false,
                    detail: mapped.detail,
                    errorCode: mapped.code
                )
            }
        }
        #else
        return AppleResultFactories.shared.smbTestResult(
            ok: false,
            encrypted: false,
            detail: "AMSMB2 framework not linked",
            errorCode: "SMB_ERR_GENERIC"
        )
        #endif
    }

    func deleteRecordingResult(config: SmbDvrConfig, relativePath: String) -> SmbDeleteResult {
        #if canImport(AMSMB2)
        return runSync {
            do {
                let (client, share) = try self.makeClient(config: config)
                try await client.connectShare(name: share)
                let clean = Self.cleanRelativePath(relativePath)
                guard !clean.isEmpty else {
                    return AppleResultFactories.shared.smbDeleteFailed(reason: "INVALID_PATH")
                }
                do {
                    try await client.removeItem(atPath: clean)
                    return AppleResultFactories.shared.smbDeleted()
                } catch {
                    if Self.isNotFoundError(error) {
                        return AppleResultFactories.shared.smbDeleteNotFound()
                    }
                    return AppleResultFactories.shared.smbDeleteFailed(reason: error.localizedDescription)
                }
            } catch {
                return AppleResultFactories.shared.smbDeleteFailed(reason: error.localizedDescription)
            }
        }
        #else
        return AppleResultFactories.shared.smbDeleteFailed(reason: "AMSMB2 not linked")
        #endif
    }

    func recordingSizeResult(config: SmbDvrConfig, relativePath: String) -> SmbSizeResult {
        #if canImport(AMSMB2)
        return runSync {
            do {
                let (client, share) = try self.makeClient(config: config)
                try await client.connectShare(name: share)
                let clean = Self.cleanRelativePath(relativePath)
                let attrs = try await client.attributesOfItem(atPath: clean)
                let size = (attrs[.fileSizeKey] as? NSNumber)?.int64Value ?? 0
                return AppleResultFactories.shared.smbSizeFound(bytes: size)
            } catch {
                if Self.isNotFoundError(error) {
                    return AppleResultFactories.shared.smbSizeNotFound()
                }
                return AppleResultFactories.shared.smbSizeUnreachable()
            }
        }
        #else
        return AppleResultFactories.shared.smbSizeUnreachable()
        #endif
    }

    func readTextFileResult(config: SmbDvrConfig, relativePath: String, maxBytes: Int32) -> SmbTextReadResult {
        #if canImport(AMSMB2)
        return runSync {
            do {
                let (client, share) = try self.makeClient(config: config)
                try await client.connectShare(name: share)
                return await self.readTextFileInternal(client: client, cleanPath: Self.cleanRelativePath(relativePath), maxBytes: Int(maxBytes))
            } catch {
                return AppleResultFactories.shared.smbTextReadError()
            }
        }
        #else
        return AppleResultFactories.shared.smbTextReadError()
        #endif
    }

    func writeTextFileAtomic(config: SmbDvrConfig, relativePath: String, content: String) -> Bool {
        #if canImport(AMSMB2)
        return runSync {
            do {
                let (client, share) = try self.makeClient(config: config)
                try await client.connectShare(name: share)
                return await self.writeTextAtomicInternal(client: client, cleanPath: Self.cleanRelativePath(relativePath), content: content)
            } catch {
                return false
            }
        }
        #else
        return false
        #endif
    }

    func withExclusiveIndexLockSession(
        config: SmbDvrConfig,
        lockRelativePath: String,
        maxAttempts: Int32,
        block: @escaping (SmbIndexSession) -> KotlinBoolean
    ) -> Bool {
        #if canImport(AMSMB2)
        return runSync {
            do {
                let (client, share) = try self.makeClient(config: config)
                try await client.connectShare(name: share)
                let cleanLock = Self.cleanRelativePath(lockRelativePath)
                guard !cleanLock.isEmpty else { return false }
                let lockParent = (cleanLock as NSString).deletingLastPathComponent
                if !lockParent.isEmpty && lockParent != "." {
                    try await self.ensureDirectory(client: client, path: lockParent)
                }

                // Lease-based exclusive lock file with stale recovery (> 30s) & atomic rename probe.
                let tempLock = "\(cleanLock).tmp.\(UUID().uuidString.prefix(8))"
                let token = "apple:\(UUID().uuidString)"
                let attempts = max(1, Int(maxAttempts))
                var acquired = false

                for attempt in 0..<attempts {
                    if let attrs = try? await client.attributesOfItem(atPath: cleanLock),
                       let mod = attrs[.contentModificationDateKey] as? Date,
                       Date().timeIntervalSince(mod) < 30.0 {
                        let backoffNs = UInt64(min(500, 75 + attempt * 50)) * 1_000_000
                        try? await Task.sleep(nanoseconds: backoffNs)
                        continue
                    } else if (try? await client.attributesOfItem(atPath: cleanLock)) != nil {
                        try? await client.removeItem(atPath: cleanLock)
                    }

                    do {
                        try await client.write(data: Data(token.utf8), toPath: tempLock, progress: { _ in true })
                        try? await client.removeItem(atPath: cleanLock)
                        try await client.moveItem(atPath: tempLock, toPath: cleanLock)
                        acquired = true
                        break
                    } catch {
                        try? await client.removeItem(atPath: tempLock)
                        let backoffNs = UInt64(min(500, 75 + attempt * 50)) * 1_000_000
                        try? await Task.sleep(nanoseconds: backoffNs)
                    }
                }

                guard acquired else { return false }
                defer {
                    let semaphore = DispatchSemaphore(value: 0)
                    Task.detached {
                        try? await client.removeItem(atPath: cleanLock)
                        semaphore.signal()
                    }
                    _ = semaphore.wait(timeout: .now() + 3.0)
                }

                let session = AppleSmbIndexSession(owner: self, client: client)
                return block(session).boolValue
            } catch {
                return false
            }
        }
        #else
        return false
        #endif
    }

    /// Reads raw bytes from an SMB relative file path for playback staging when needed.
    func readFileData(config: SmbDvrConfig, relativePath: String, maxBytes: Int = 64 * 1024 * 1024) async throws -> Data {
        #if canImport(AMSMB2)
        let (client, share) = try makeClient(config: config)
        try await client.connectShare(name: share)
        let clean = Self.cleanRelativePath(relativePath)
        var collected = Data()
        for try await chunk in client.contents(atPath: clean, range: UInt64(0)..<UInt64(maxBytes)) {
            collected.append(chunk)
        }
        return collected
        #else
        throw NSError(domain: "AppleSmbClient", code: -1)
        #endif
    }

    #if canImport(AMSMB2)
    fileprivate func readTextFileInternal(client: SMB2Manager, cleanPath: String, maxBytes: Int) async -> SmbTextReadResult {
        guard !cleanPath.isEmpty else {
            return AppleResultFactories.shared.smbTextNotFound()
        }
        do {
            var buf = Data()
            let limit = UInt64(max(1024, maxBytes))
            for try await chunk in client.contents(atPath: cleanPath, range: UInt64(0)..<limit) {
                buf.append(chunk)
                if buf.count >= Int(limit) { break }
            }
            guard let text = String(data: buf, encoding: .utf8) else {
                return AppleResultFactories.shared.smbTextReadError()
            }
            return AppleResultFactories.shared.smbTextFound(text: text)
        } catch {
            if Self.isNotFoundError(error) {
                return AppleResultFactories.shared.smbTextNotFound()
            }
            return AppleResultFactories.shared.smbTextReadError()
        }
    }

    fileprivate func writeTextAtomicInternal(client: SMB2Manager, cleanPath: String, content: String) async -> Bool {
        guard !cleanPath.isEmpty else { return false }
        let parent = (cleanPath as NSString).deletingLastPathComponent
        if !parent.isEmpty && parent != "." {
            try? await ensureDirectory(client: client, path: parent)
        }
        let tempPath = "\(cleanPath).tmp.\(UUID().uuidString.prefix(8))"
        do {
            try await client.write(data: Data(content.utf8), toPath: tempPath, progress: { _ in true })
            try? await client.removeItem(atPath: cleanPath)
            try await client.moveItem(atPath: tempPath, toPath: cleanPath)
            return true
        } catch {
            try? await client.removeItem(atPath: tempPath)
            return false
        }
    }

    private func makeClient(config: SmbDvrConfig) throws -> (SMB2Manager, String) {
        let host = config.host.trimmingCharacters(in: .whitespacesAndNewlines)
        let share = Self.cleanShare(config.share)
        guard !host.isEmpty, !share.isEmpty,
              let url = URL(string: "smb://\(host)") else {
            throw NSError(domain: "AppleSmbClient", code: -2, userInfo: [NSLocalizedDescriptionKey: "Invalid SMB host or share"])
        }
        let user: String
        if !config.domain.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && !config.username.isEmpty {
            user = "\(config.domain.trimmingCharacters(in: .whitespacesAndNewlines))\\\(config.username)"
        } else {
            user = config.username.isEmpty ? "guest" : config.username
        }
        let credential = URLCredential(user: user, password: config.password, persistence: .forSession)
        guard let manager = SMB2Manager(url: url, credential: credential) else {
            throw NSError(domain: "AppleSmbClient", code: -3, userInfo: [NSLocalizedDescriptionKey: "Could not initialize SMB2 client"])
        }
        return (manager, share)
    }

    private func ensureDirectory(client: SMB2Manager, path: String) async throws {
        let parts = path.split(separator: "/").map(String.init).filter { !$0.isEmpty }
        var cur = ""
        for part in parts {
            cur = cur.isEmpty ? part : "\(cur)/\(part)"
            if (try? await client.attributesOfItem(atPath: cur)) == nil {
                do {
                    try await client.createDirectory(atPath: cur)
                } catch {
                    // Directory may have been created concurrently.
                    if (try? await client.attributesOfItem(atPath: cur)) == nil {
                        throw error
                    }
                }
            }
        }
    }

    fileprivate func runSync<T>(_ work: @escaping () async -> T) -> T {
        let semaphore = DispatchSemaphore(value: 0)
        var output: T!
        Task.detached(priority: .userInitiated) {
            output = await work()
            semaphore.signal()
        }
        semaphore.wait()
        return output
    }
    #endif

    private static func cleanShare(_ raw: String) -> String {
        raw.trimmingCharacters(in: CharacterSet(charactersIn: "/\\ "))
    }

    private static func cleanSubdir(_ raw: String) -> String {
        raw.replacingOccurrences(of: "\\", with: "/")
            .split(separator: "/")
            .map(String.init)
            .filter { !$0.isEmpty && $0 != "." && $0 != ".." }
            .joined(separator: "/")
    }

    private static func cleanRelativePath(_ raw: String) -> String {
        cleanSubdir(raw)
    }

    private static func isNotFoundError(_ error: Error) -> Bool {
        let ns = error as NSError
        if ns.domain == NSPOSIXErrorDomain && ns.code == Int(ENOENT) {
            return true
        }
        let msg = error.localizedDescription.lowercased()
        return msg.contains("no such file") || msg.contains("object_name_not_found") || msg.contains("not found")
    }

    private static func mapSmbError(_ error: Error) -> (code: String, detail: String) {
        let ns = error as NSError
        let msg = error.localizedDescription
        let lower = msg.lowercased()
        if lower.contains("access") || lower.contains("denied") || (ns.domain == NSPOSIXErrorDomain && ns.code == Int(EACCES)) {
            return ("SMB_ERR_ACCESS_DENIED", msg)
        }
        if lower.contains("logon") || lower.contains("auth") || lower.contains("password") || lower.contains("credential") {
            return ("SMB_ERR_AUTH_FAILED", msg)
        }
        if lower.contains("bad_network_name") || lower.contains("share") {
            return ("SMB_ERR_SHARE_NOT_FOUND", msg)
        }
        if lower.contains("timed out") || (ns.domain == NSPOSIXErrorDomain && ns.code == Int(ETIMEDOUT)) {
            return ("SMB_ERR_TIMEOUT", msg)
        }
        if lower.contains("host") || lower.contains("dns") {
            return ("SMB_ERR_HOST_UNRESOLVED", msg)
        }
        if lower.contains("refused") || lower.contains("unreachable") {
            return ("SMB_ERR_UNREACHABLE", msg)
        }
        return ("SMB_ERR_GENERIC", msg)
    }
}

#if canImport(AMSMB2)
private final class AppleSmbIndexSession: NSObject, SmbIndexSession {
    private let owner: AppleSmbClient
    private let client: SMB2Manager

    init(owner: AppleSmbClient, client: SMB2Manager) {
        self.owner = owner
        self.client = client
        super.init()
    }

    func readTextFileResult(cleanPath: String, maxBytes: Int32) -> SmbTextReadResult {
        owner.runSync {
            await self.owner.readTextFileInternal(client: self.client, cleanPath: cleanPath, maxBytes: Int(maxBytes))
        }
    }

    func writeTextFileAtomic(cleanPath: String, content: String) -> Bool {
        owner.runSync {
            await self.owner.writeTextAtomicInternal(client: self.client, cleanPath: cleanPath, content: content)
        }
    }
}
#endif
