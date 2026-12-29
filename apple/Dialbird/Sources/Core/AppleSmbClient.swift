import Foundation
import Network
import DialbirdCore
#if canImport(AMSMB2)
import AMSMB2
#endif

/// One clock covers lookup, connection, fallback and dispatch of a destructive operation.
/// The caller may abandon work only while it is still read-only. Once a request owns
/// the claim, keep it until the bounded transport and any read-back have settled.
final class RemoteRemovalDeadline: @unchecked Sendable {
    let deadline: DispatchTime
    private let lock = NSLock()
    private var started = false
    private var expired = false

    init(seconds: TimeInterval) {
        deadline = .now() + max(0, seconds)
    }

    var remaining: TimeInterval {
        let now = DispatchTime.now().uptimeNanoseconds
        let end = deadline.uptimeNanoseconds
        return now >= end ? 0 : Double(end - now) / 1_000_000_000
    }

    func begin() -> TimeInterval? {
        lock.lock()
        defer { lock.unlock() }
        let budget = remaining
        guard !expired, !started, budget >= 0.5 else { return nil }
        started = true
        return budget
    }

    func expireBeforeStart() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard !started else { return false }
        expired = true
        return true
    }

    func wait(for worker: Task<Void, Never>, signal: DispatchSemaphore) -> Bool {
        guard signal.wait(timeout: deadline) == .timedOut else { return true }
        if expireBeforeStart() {
            worker.cancel()
            return false
        }
        signal.wait()
        return true
    }
}

/// Native iOS/iPadOS/tvOS SMBv2/3 recording, index storage, and streaming HTTP loopback proxy backed by AMSMB2.
/// Registered into `:core-data` via `AppleSmbBridge.shared.register(delegate:)`.
final class AppleSmbClient: NSObject, AppleSmbDelegate, @unchecked Sendable {
    static let shared = AppleSmbClient()
    static let maxAtomicTextBytes = 2 * 1024 * 1024
    fileprivate static let smbReadWindowBytes: UInt64 = 1024 * 1024

    private let syncWorkQueue = DispatchQueue(label: "com.dialbird.smb.sync", attributes: .concurrent)
    private var streamProxy: SmbLoopbackStreamProxy?
    private let proxyLock = NSLock()

    private override init() {
        super.init()
    }

    func register() {
        AppleSmbBridge.shared.register(delegate: self)
    }

    #if canImport(AMSMB2)
    /// M07: Always attempt SMB3 encryption first; retry unencrypted only when the user enabled the fallback.
    fileprivate static func connectShareEncryptedFirst(
        client: SMB2Manager,
        share: String,
        allowFallback: Bool,
        removal: RemoteRemovalDeadline? = nil
    ) async throws -> Bool {
        try Task.checkCancellation()
        do {
            try await client.connectShare(name: share, encrypted: true)
            return true
        } catch {
            guard allowFallback else { throw error }
            try Task.checkCancellation()
            if let removal {
                let budget = removal.remaining
                guard budget >= 0.5 else { throw URLError(.timedOut) }
                client.timeout = min(15, budget)
            }
            try await client.connectShare(name: share, encrypted: false)
            return false
        }
    }
    #endif

    func testConnection(config: SmbDvrConfig) -> SmbTestResult {
        #if canImport(AMSMB2)
        let configBox = UncheckedSendable(value: config)
        let requireEncryption = !config.allowUnencryptedSmb2Fallback
        return runSyncBounded(
            timeoutSeconds: 12.0,
            fallback: AppleResultFactories.shared.smbTestResult(
                ok: false,
                encrypted: false,
                detail: "SMB connection test timed out",
                errorCode: "SMB_ERR_TIMEOUT"
            )
        ) {
            do {
                let cfg = configBox.value
                let (client, share) = try self.makeClient(config: cfg, timeoutSeconds: 8.0)
                let negotiatedEncrypted = try await Self.connectShareEncryptedFirst(
                    client: client,
                    share: share,
                    allowFallback: cfg.allowUnencryptedSmb2Fallback
                )
                let cleanSubdir = Self.cleanSubdir(cfg.subdir)
                if !cleanSubdir.isEmpty {
                    try await self.ensureDirectory(client: client, path: cleanSubdir)
                }
                let probeName = cleanSubdir.isEmpty
                    ? ".dialbird_probe_\(UUID().uuidString.prefix(8))"
                    : "\(cleanSubdir)/.dialbird_probe_\(UUID().uuidString.prefix(8))"
                try await client.write(data: Data("dialbird-ok".utf8), toPath: probeName, progress: { _ in true })
                try? await client.removeItem(atPath: probeName)
                return AppleResultFactories.shared.smbTestResult(
                    ok: true,
                    encrypted: negotiatedEncrypted,
                    detail: "",
                    errorCode: nil
                )
            } catch {
                let mapped = Self.mapSmbError(error, encryptionRequired: requireEncryption)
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
        let configBox = UncheckedSendable(value: config)
        let removal = RemoteRemovalDeadline(seconds: 18)
        return runSyncBounded(
            timeoutSeconds: 18,
            removal: removal,
            fallback: AppleResultFactories.shared.smbDeleteFailed(reason: "SMB connection timed out before deletion")
        ) {
            do {
                let cfg = configBox.value
                let (client, share) = try self.makeClient(config: cfg)
                _ = try await Self.connectShareEncryptedFirst(
                    client: client, share: share, allowFallback: cfg.allowUnencryptedSmb2Fallback, removal: removal
                )
                let clean = Self.cleanRelativePath(relativePath)
                guard !clean.isEmpty else {
                    return AppleResultFactories.shared.smbDeleteFailed(reason: "INVALID_PATH")
                }
                guard let budget = removal.begin() else {
                    return AppleResultFactories.shared.smbDeleteFailed(reason: "SMB connection timed out before deletion")
                }
                client.timeout = min(15, budget)
                do {
                    try await client.removeItem(atPath: clean)
                    return AppleResultFactories.shared.smbDeleted()
                } catch let deleteError {
                    if Self.isNotFoundError(deleteError) {
                        return AppleResultFactories.shared.smbDeleteNotFound()
                    }
                    // A lost reply can mean the server committed the delete. Never retry blindly.
                    client.timeout = 3
                    do {
                        _ = try await client.attributesOfItem(atPath: clean)
                    } catch {
                        if Self.isNotFoundError(error) { return AppleResultFactories.shared.smbDeleteNotFound() }
                        return AppleResultFactories.shared.smbDeleteFailed(reason: "Deletion unconfirmed. Refresh NAS recordings before retrying.")
                    }
                    return AppleResultFactories.shared.smbDeleteFailed(reason: deleteError.localizedDescription)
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
        let clean = Self.cleanRelativePath(relativePath)
        guard !clean.isEmpty else {
            return AppleResultFactories.shared.smbSizeNotFound()
        }
        let configBox = UncheckedSendable(value: config)
        return runSyncBounded(
            timeoutSeconds: 3.5,
            fallback: AppleResultFactories.shared.smbSizeUnreachable()
        ) {
            let client: SMB2Manager
            let share: String
            do {
                let cfg = configBox.value
                (client, share) = try self.makeClient(config: cfg, timeoutSeconds: 2.5)
                _ = try await Self.connectShareEncryptedFirst(client: client, share: share, allowFallback: cfg.allowUnencryptedSmb2Fallback)
            } catch {
                return AppleResultFactories.shared.smbSizeUnreachable()
            }
            do {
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
        let configBox = UncheckedSendable(value: config)
        return runSyncBounded(
            timeoutSeconds: 18.0,
            fallback: AppleResultFactories.shared.smbTextReadError()
        ) {
            do {
                let cfg = configBox.value
                let (client, share) = try self.makeClient(config: cfg)
                _ = try await Self.connectShareEncryptedFirst(client: client, share: share, allowFallback: cfg.allowUnencryptedSmb2Fallback)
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
        let configBox = UncheckedSendable(value: config)
        return runSyncBounded(timeoutSeconds: 20.0, fallback: false) {
            do {
                let cfg = configBox.value
                let (client, share) = try self.makeClient(config: cfg)
                _ = try await Self.connectShareEncryptedFirst(client: client, share: share, allowFallback: cfg.allowUnencryptedSmb2Fallback)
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
        let cleanLock = Self.cleanRelativePath(lockRelativePath)
        guard !cleanLock.isEmpty else { return false }

        let rawHost = config.host.trimmingCharacters(in: .whitespacesAndNewlines)
        let share = Self.cleanShare(config.share)
        guard !share.isEmpty, let host = Self.smbAuthority(rawHost) else { return false }
        let credentials = Self.normalizeSmbCredentials(
            username: config.username,
            password: config.password,
            domain: config.domain
        )
        final class ExclusiveOpenClaimState: @unchecked Sendable {
            private let lock = NSLock()
            private var callerTimedOut = false
            private var openedConnection: AppleSmbExclusiveIndexConnection?

            func deliver(_ conn: AppleSmbExclusiveIndexConnection?) {
                lock.lock()
                if callerTimedOut {
                    lock.unlock()
                    conn?.close()
                } else {
                    openedConnection = conn
                    lock.unlock()
                }
            }

            func claim(timedOut: Bool) -> AppleSmbExclusiveIndexConnection? {
                lock.lock()
                defer { lock.unlock() }
                if timedOut {
                    callerTimedOut = true
                }
                let conn = openedConnection
                openedConnection = nil
                return conn
            }
        }

        let openTimeoutSec = TimeInterval(max(18, min(60, 16 + Int(max(1, maxAttempts)))))
        let claimState = ExclusiveOpenClaimState()
        let requireEncryption = !config.allowUnencryptedSmb2Fallback
        let semaphore = DispatchSemaphore(value: 0)
        syncWorkQueue.async {
            Task.detached(priority: .userInitiated) {
                let conn = await AppleSmbExclusiveIndexConnection.open(
                    host: host,
                    share: share,
                    user: credentials.user,
                    password: credentials.password,
                    domain: credentials.domain,
                    requireEncryption: requireEncryption,
                    path: cleanLock,
                    maxAttempts: Int(maxAttempts)
                )
                claimState.deliver(conn)
                semaphore.signal()
            }
        }
        let waitRes = semaphore.wait(timeout: .now() + openTimeoutSec)
        let acquired = claimState.claim(timedOut: waitRes == .timedOut)
        if waitRes == .timedOut {
            acquired?.close()
            return false
        }
        guard let connection = acquired else { return false }
        defer { connection.close() }
        let session = AppleSmbIndexSession(owner: self, ops: connection.makeFileOps())
        return block(session).boolValue
        #else
        return false
        #endif
    }

    /// Returns a localhost HTTP range-streaming loopback URL backed by `AMSMB2` chunked reads,
    /// avoiding full-file RAM buffering and supporting seeking & live chase-play.
    func streamingLoopbackUrl(config: SmbDvrConfig, relativePath: String) -> String? {
        #if canImport(AMSMB2)
        let clean = Self.cleanRelativePath(relativePath)
        guard !clean.isEmpty else { return nil }
        proxyLock.lock()
        if streamProxy == nil {
            let proxy = SmbLoopbackStreamProxy(smbClient: self)
            proxy.start()
            streamProxy = proxy
        }
        let proxy = streamProxy
        proxyLock.unlock()
        return proxy?.registerStreamUrl(config: config, cleanRelativePath: clean)
        #else
        _ = (config, relativePath)
        return nil
        #endif
    }

    func isRegisteredLoopbackUrl(_ url: URL) -> Bool {
        #if canImport(AMSMB2)
        proxyLock.lock()
        let proxy = streamProxy
        proxyLock.unlock()
        return proxy?.isRegisteredLoopbackUrl(url) ?? false
        #else
        _ = url
        return false
        #endif
    }

    func revokeStreamingLoopbackUrl(_ urlString: String?) {
        #if canImport(AMSMB2)
        guard let urlString, !urlString.isEmpty else { return }
        proxyLock.lock()
        let proxy = streamProxy
        proxyLock.unlock()
        proxy?.revokeStreamUrl(urlString)
        #else
        _ = urlString
        #endif
    }

    /// Off-main-thread async probe + loopback registration for `plexsmb://` or `smb://` URIs with a
    /// bounded timeout, returning `nil` when disabled, invalid, or unreachable so callers can
    /// transparently fall back to the Plex HTTP URL.
    func plexStreamingLoopbackUrlAsync(
        plexSmbUri: String,
        plexConfig: PlexConfig,
        activeBaseUrl: String,
        timeoutSeconds: TimeInterval = 2.5
    ) async -> String? {
        guard plexConfig.allowSmbDirectPath,
              let parsed = ApplePlexSmbPathHelper.parseAnySmbUri(plexSmbUri),
              let smbConfig = ApplePlexSmbPathHelper.buildSmbConfig(
                  plexConfig: plexConfig,
                  shareName: parsed.share,
                  activeBaseUrl: activeBaseUrl,
                  hostOverride: parsed.hostOverride
              ) else {
            return nil
        }
        #if canImport(AMSMB2)
        let boundedTimeout = max(0.5, min(10.0, timeoutSeconds))
        let smbConfigBox = UncheckedSendable(value: smbConfig)
        let relPath = parsed.relativePath
        let reachable = await Self.withBoundedTimeout(seconds: boundedTimeout, fallback: false) {
            do {
                try Task.checkCancellation()
                let cfg = smbConfigBox.value
                let (client, share) = try self.makeClient(config: cfg, timeoutSeconds: boundedTimeout)
                return try await withTaskCancellationHandler {
                    try Task.checkCancellation()
                    _ = try await Self.connectShareEncryptedFirst(client: client, share: share, allowFallback: cfg.allowUnencryptedSmb2Fallback)
                    try Task.checkCancellation()
                    let attrs = try await client.attributesOfItem(atPath: relPath)
                    guard ((attrs[.fileSizeKey] as? NSNumber)?.int64Value ?? 0) > 0 else { return false }
                    try Task.checkCancellation()
                    for try await chunk in client.contents(atPath: relPath, range: UInt64(0)..<UInt64(1)) {
                        if !chunk.isEmpty { return true }
                    }
                    return false
                } onCancel: {
                    client.disconnectShare(gracefully: false, completionHandler: nil)
                }
            } catch {
                return false
            }
        }
        guard reachable, !Task.isCancelled else { return nil }
        return streamingLoopbackUrl(config: smbConfig, relativePath: parsed.relativePath)
        #else
        _ = (smbConfig, timeoutSeconds)
        return nil
        #endif
    }

    /// Tests read-only reachability of a mapped Plex SMB share (used by Settings -> Test Route).
    func testPlexSmbShare(
        plexConfig: PlexConfig,
        activeBaseUrl: String,
        shareName: String
    ) -> SmbTestResult {
        guard let smbConfig = ApplePlexSmbPathHelper.buildSmbConfig(
            plexConfig: plexConfig,
            shareName: shareName,
            activeBaseUrl: activeBaseUrl
        ) else {
            return AppleResultFactories.shared.smbTestResult(
                ok: false,
                encrypted: false,
                detail: "Enter a private LAN SMB host or connect via LAN first.",
                errorCode: "NON_LAN_HOST"
            )
        }
        #if canImport(AMSMB2)
        let smbConfigBox = UncheckedSendable(value: smbConfig)
        let requireEncryption = !smbConfig.allowUnencryptedSmb2Fallback
        return runSyncBounded(
            timeoutSeconds: 8.0,
            fallback: AppleResultFactories.shared.smbTestResult(
                ok: false,
                encrypted: false,
                detail: "SMB share test timed out",
                errorCode: "SMB_ERR_TIMEOUT"
            )
        ) {
            do {
                let cfg = smbConfigBox.value
                let (client, share) = try self.makeClient(config: cfg, timeoutSeconds: 5.0)
                let negotiatedEncrypted = try await Self.connectShareEncryptedFirst(
                    client: client,
                    share: share,
                    allowFallback: cfg.allowUnencryptedSmb2Fallback
                )
                _ = try await client.contentsOfDirectory(atPath: "")
                return AppleResultFactories.shared.smbTestResult(
                    ok: true,
                    encrypted: negotiatedEncrypted,
                    detail: "SMB share /\(share) reachable on \(cfg.host)",
                    errorCode: nil
                )
            } catch {
                let mapped = Self.mapSmbError(error, encryptionRequired: requireEncryption)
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

    #if canImport(AMSMB2)
    fileprivate func readTextFileInternal(
        client: SMB2Manager,
        cleanPath: String,
        maxBytes: Int,
        allowBackupFallback: Bool = true
    ) async -> SmbTextReadResult {
        await Self.readTextFileWithOps(
            ops: makeAtomicFileOps(client: client),
            cleanPath: cleanPath,
            maxBytes: maxBytes,
            allowBackupFallback: allowBackupFallback
        )
    }

    fileprivate func writeTextAtomicInternal(
        client: SMB2Manager,
        cleanPath: String,
        content: String
    ) async -> Bool {
        guard !cleanPath.isEmpty else { return false }
        let parent = (cleanPath as NSString).deletingLastPathComponent
        if !parent.isEmpty && parent != "." {
            try? await ensureDirectory(client: client, path: parent)
        }
        return await Self.writeTextAtomicWithOps(
            ops: makeAtomicFileOps(client: client),
            cleanPath: cleanPath,
            content: content
        )
    }

    private func makeAtomicFileOps(client: SMB2Manager) -> SmbAtomicFileOps {
        SmbAtomicFileOps(
            fileExists: { path in
                do {
                    _ = try await client.attributesOfItem(atPath: path)
                    return true
                } catch {
                    if Self.isNotFoundError(error) {
                        return false
                    }
                    throw error
                }
            },
            readData: { path, limit in
                let attrs = try await client.attributesOfItem(atPath: path)
                if let fileSize = (attrs[.fileSizeKey] as? NSNumber)?.uint64Value, fileSize >= limit {
                    throw NSError(
                        domain: NSPOSIXErrorDomain,
                        code: Int(EFBIG),
                        userInfo: [NSLocalizedDescriptionKey: "SMB text file exceeds maximum allowed byte limit."]
                    )
                }
                var buf = Data()
                for try await chunk in client.contents(atPath: path, range: UInt64(0)..<limit) {
                    if UInt64(buf.count + chunk.count) >= limit {
                        throw NSError(
                            domain: NSPOSIXErrorDomain,
                            code: Int(EFBIG),
                            userInfo: [NSLocalizedDescriptionKey: "SMB text file exceeds maximum allowed byte limit."]
                        )
                    }
                    buf.append(chunk)
                }
                return buf
            },
            writeData: { data, path in
                try await client.write(data: data, toPath: path, progress: { _ in true })
            },
            moveItem: { src, dst in
                try await client.moveItem(atPath: src, toPath: dst)
            },
            removeItem: { path in
                try await client.removeItem(atPath: path)
            }
        )
    }

    fileprivate func makeClient(config: SmbDvrConfig, timeoutSeconds: TimeInterval = 15.0) throws -> (SMB2Manager, String) {
        let rawHost = config.host.trimmingCharacters(in: .whitespacesAndNewlines)
        let share = Self.cleanShare(config.share)
        guard !share.isEmpty, let urlHost = Self.smbAuthority(rawHost) else {
            throw NSError(domain: "AppleSmbClient", code: -2, userInfo: [NSLocalizedDescriptionKey: "Invalid or non-LAN SMB host or share"])
        }
        guard let comps = URLComponents(string: "smb://\(urlHost)"),
              comps.scheme == "smb",
              comps.user == nil,
              comps.password == nil,
              comps.path.isEmpty,
              comps.query == nil,
              comps.fragment == nil,
              let url = comps.url else {
            throw NSError(domain: "AppleSmbClient", code: -2, userInfo: [NSLocalizedDescriptionKey: "Invalid SMB host URL"])
        }
        let creds = Self.normalizeSmbCredentials(
            username: config.username,
            password: config.password,
            domain: config.domain
        )
        let credential = URLCredential(user: creds.user, password: creds.password, persistence: .forSession)
        guard let manager = SMB2Manager(url: url, domain: creds.domain, credential: credential) else {
            throw NSError(domain: "AppleSmbClient", code: -3, userInfo: [NSLocalizedDescriptionKey: "Could not initialize SMB2 client"])
        }
        manager.timeout = max(0.5, timeoutSeconds)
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
                    if (try? await client.attributesOfItem(atPath: cur)) == nil {
                        throw error
                    }
                }
            }
        }
    }

    fileprivate func runSyncBounded<T>(
        timeoutSeconds: TimeInterval,
        removal: RemoteRemovalDeadline? = nil,
        fallback: T,
        _ work: @escaping @Sendable () async -> T
    ) -> T {
        let semaphore = DispatchSemaphore(value: 0)
        let box = LockedBox<T>()
        let worker = Task.detached(priority: .userInitiated) {
            box.set(await work())
            semaphore.signal()
        }
        if let removal {
            guard removal.wait(for: worker, signal: semaphore) else { return fallback }
        } else if semaphore.wait(timeout: .now() + max(0.1, timeoutSeconds)) == .timedOut {
            worker.cancel()
            return fallback
        }
        return box.get() ?? fallback
    }
    #endif

    struct SmbCredentialsSpec: Equatable, Sendable {
        let user: String
        let domain: String
        let password: String
    }

    /// Normalizes SMB credentials supporting both explicit `domain:` and `"DOMAIN\\user"` forms,
    /// leaving `domain` empty (`""`) when blank so standard user authentication continues cleanly.
    static func normalizeSmbCredentials(
        username: String,
        password: String,
        domain: String
    ) -> SmbCredentialsSpec {
        let trimmedUser = username.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedDomain = domain.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmedUser.isEmpty {
            return SmbCredentialsSpec(user: "guest", domain: "", password: password)
        }
        if let slashIdx = trimmedUser.firstIndex(of: "\\") {
            let inlineDomain = String(trimmedUser[..<slashIdx]).trimmingCharacters(in: .whitespacesAndNewlines)
            let inlineUser = String(trimmedUser[trimmedUser.index(after: slashIdx)...]).trimmingCharacters(in: .whitespacesAndNewlines)
            let effectiveUser = inlineUser.isEmpty ? "guest" : inlineUser
            let effectiveDomain = effectiveUser == "guest" ? "" : (inlineDomain.isEmpty ? trimmedDomain : inlineDomain)
            return SmbCredentialsSpec(user: effectiveUser, domain: effectiveDomain, password: password)
        }
        return SmbCredentialsSpec(user: trimmedUser, domain: trimmedDomain, password: password)
    }

    static func withBoundedTimeout<T: Sendable>(
        seconds: TimeInterval,
        fallback: T,
        operation: @escaping @Sendable () async -> T
    ) async -> T {
        let clampedNs = UInt64(max(0.05, seconds) * 1_000_000_000)
        guard !Task.isCancelled else { return fallback }
        // A task group must join a non-cooperative socket operation, even after cancelAll().
        // Finish a single-result stream on expiry and let the cancelled worker disconnect.
        let (stream, result) = AsyncStream<T>.makeStream(bufferingPolicy: .bufferingNewest(1))
        let worker = Task.detached(priority: .userInitiated) {
            result.yield(await operation())
            result.finish()
        }
        let timer = Task.detached {
            try? await Task.sleep(nanoseconds: clampedNs)
            result.finish()
        }
        defer {
            timer.cancel()
            worker.cancel()
            result.finish()
        }
        var iterator = stream.makeAsyncIterator()
        return await iterator.next() ?? fallback
    }

    struct SmbAtomicFileOps {
        let fileExists: (String) async throws -> Bool
        let readData: (String, UInt64) async throws -> Data
        let writeData: (Data, String) async throws -> Void
        let moveItem: (String, String) async throws -> Void
        let removeItem: (String) async throws -> Void
    }

    static func readTextFileWithOps(
        ops: SmbAtomicFileOps,
        cleanPath: String,
        maxBytes: Int,
        allowBackupFallback: Bool = true
    ) async -> SmbTextReadResult {
        let primary = await readSingleTextFileWithOps(ops: ops, cleanPath: cleanPath, maxBytes: maxBytes)
        if primary is SmbTextReadResult.NotFound,
           allowBackupFallback,
           !cleanPath.isEmpty,
           !cleanPath.hasSuffix(".prev") {
            return await readSingleTextFileWithOps(ops: ops, cleanPath: "\(cleanPath).prev", maxBytes: maxBytes)
        }
        return primary
    }

    private static func readSingleTextFileWithOps(
        ops: SmbAtomicFileOps,
        cleanPath: String,
        maxBytes: Int
    ) async -> SmbTextReadResult {
        guard !cleanPath.isEmpty else {
            return AppleResultFactories.shared.smbTextNotFound()
        }
        guard maxBytes > 0 else {
            return AppleResultFactories.shared.smbTextReadError()
        }
        let effectiveMax = min(maxBytes, maxAtomicTextBytes)
        do {
            let limit = UInt64(effectiveMax) + 1
            let buf = try await ops.readData(cleanPath, limit)
            guard buf.count <= effectiveMax, let text = String(data: buf, encoding: .utf8) else {
                return AppleResultFactories.shared.smbTextReadError()
            }
            return AppleResultFactories.shared.smbTextFound(text: text)
        } catch {
            if isNotFoundError(error) {
                return AppleResultFactories.shared.smbTextNotFound()
            }
            return AppleResultFactories.shared.smbTextReadError()
        }
    }

    /// Two-phase generation swap (`cleanPath` -> `.prev`, `tempPath` -> `cleanPath`) so a failed or
    /// interrupted move never leaves both the primary and backup absent, rolling back `.prev` on failure.
    static func writeTextAtomicWithOps(
        ops: SmbAtomicFileOps,
        cleanPath: String,
        content: String
    ) async -> Bool {
        guard !cleanPath.isEmpty else { return false }
        let payload = Data(content.utf8)
        guard payload.count <= maxAtomicTextBytes else { return false }
        let tempPath = "\(cleanPath).tmp.\(UUID().uuidString.prefix(8))"
        let prevPath = "\(cleanPath).prev"
        var movedPrimaryToPrev = false
        do {
            try await ops.writeData(payload, tempPath)
            let primaryExists = try await ops.fileExists(cleanPath)
            if primaryExists {
                do {
                    try await ops.removeItem(prevPath)
                } catch {
                    if !isNotFoundError(error) {
                        throw error
                    }
                }
                try await ops.moveItem(cleanPath, prevPath)
                movedPrimaryToPrev = true
            }
            try await ops.moveItem(tempPath, cleanPath)
            try? await ops.removeItem(prevPath)
            return true
        } catch {
            if movedPrimaryToPrev {
                try? await ops.moveItem(prevPath, cleanPath)
            }
            try? await ops.removeItem(tempPath)
            return false
        }
    }

    private static func smbAuthority(_ raw: String) -> String? {
        guard let endpoint = SmbRecordingStorage.shared.parseHostAndPort(rawHost: raw),
              let host = AppleNetworkAddressPolicy.validatedLanHostForUrl(endpoint.host, allowLoopback: true),
              SmbRecordingStorage.shared.isAllowedLanSmbHost(host: endpoint.host) else { return nil }
        return endpoint.port == 445 ? host : "\(host):\(endpoint.port)"
    }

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

    static func cleanRelativePath(_ raw: String) -> String {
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

    private static func mapSmbError(_ error: Error, encryptionRequired: Bool) -> (code: String, detail: String) {
        let ns = error as NSError
        let msg = error.localizedDescription
        let lower = msg.lowercased()
        if encryptionRequired && (lower.contains("encrypt") || lower.contains("smb3") || lower.contains("seal")) {
            return ("SMB_ERR_ENCRYPTION_REQUIRED", msg)
        }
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
private final class AppleSmbIndexSession: NSObject, SmbIndexSession, @unchecked Sendable {
    private let owner: AppleSmbClient
    private let ops: AppleSmbClient.SmbAtomicFileOps
    private let operations = NSLock()

    init(owner: AppleSmbClient, ops: AppleSmbClient.SmbAtomicFileOps) {
        self.owner = owner
        self.ops = ops
        super.init()
    }

    func readTextFileResult(cleanPath: String, maxBytes: Int32) -> SmbTextReadResult {
        operations.lock()
        defer { operations.unlock() }
        return owner.runSyncBounded(
            timeoutSeconds: 18.0,
            fallback: AppleResultFactories.shared.smbTextReadError()
        ) {
            await AppleSmbClient.readTextFileWithOps(ops: self.ops, cleanPath: cleanPath, maxBytes: Int(maxBytes))
        }
    }

    func writeTextFileAtomic(cleanPath: String, content: String) -> Bool {
        operations.lock()
        defer { operations.unlock() }
        return owner.runSyncBounded(timeoutSeconds: 20.0, fallback: false) {
            await AppleSmbClient.writeTextAtomicWithOps(ops: self.ops, cleanPath: cleanPath, content: content)
        }
    }
}
#endif

/// Bounded in-flight staging buffer enforcing flush threshold & hard memory ceiling for SMB proxy streaming.
struct SmbProxyChunkBuffer {
    let flushThresholdBytes: Int
    let maxBufferBytes: Int
    private(set) var buffer: Data

    init(
        flushThresholdBytes: Int = 256 * 1024,
        maxBufferBytes: Int = 1024 * 1024
    ) {
        let safeMax = max(1, maxBufferBytes)
        let safeFlush = max(1, min(flushThresholdBytes, safeMax))
        self.flushThresholdBytes = safeFlush
        self.maxBufferBytes = safeMax
        self.buffer = Data()
        self.buffer.reserveCapacity(safeMax)
    }

    mutating func append(_ chunk: Data, flush: (Data) async throws -> Void) async throws {
        guard !chunk.isEmpty else { return }
        var offset = chunk.startIndex
        while offset < chunk.endIndex {
            let room = maxBufferBytes - buffer.count
            if room <= 0 {
                let toSend = buffer
                buffer.removeAll(keepingCapacity: true)
                try await flush(toSend)
                continue
            }
            // H28: Avoid RandomAccessCollection.index(_:offsetBy:) trapping when room > remaining bytes in chunk.
            let take = min(room, chunk.endIndex - offset)
            let end = offset + take
            buffer.append(chunk[offset..<end])
            offset = end
            if buffer.count >= flushThresholdBytes {
                let toSend = buffer
                buffer.removeAll(keepingCapacity: true)
                try await flush(toSend)
            }
        }
    }

    mutating func drain(flush: (Data) async throws -> Void) async throws {
        guard !buffer.isEmpty else { return }
        let toSend = buffer
        buffer.removeAll(keepingCapacity: true)
        try await flush(toSend)
    }
}

#if canImport(AMSMB2)
/// Loopback-only HTTP/1.1 Range-streaming proxy serving SMB files chunk-by-chunk via AMSMB2
/// with bounded route table, concurrent stream cap, and bounded staging backpressure.
private final class SmbLoopbackStreamProxy: @unchecked Sendable {
    static let maxRegisteredRoutes = 16
    static let maxConcurrentStreams = 6
    private static let maxHeaderBytes = 16 * 1024
    private static let headerReadTimeoutSeconds: TimeInterval = 5.0

    private weak var smbClient: AppleSmbClient?
    private var listener: NWListener?
    private let queue = DispatchQueue(label: "com.dialbird.smb.proxy")
    private var port: UInt16 = 0
    private let token = UUID().uuidString.replacingOccurrences(of: "-", with: "")
    private var targets: [String: (config: SmbDvrConfig, cleanPath: String)] = [:]
    private var targetOrder: [String] = []
    private var activeStreams: Int = 0
    private let readyCondition = NSCondition()

    init(smbClient: AppleSmbClient) {
        self.smbClient = smbClient
    }

    func start() {
        readyCondition.lock()
        if listener != nil {
            readyCondition.unlock()
            return
        }
        let params = NWParameters.tcp
        params.requiredLocalEndpoint = NWEndpoint.hostPort(host: "127.0.0.1", port: .any)
        guard let nwListener = try? NWListener(using: params) else {
            readyCondition.unlock()
            return
        }
        listener = nwListener
        port = 0
        readyCondition.unlock()

        nwListener.stateUpdateHandler = { [weak self, weak nwListener] state in
            guard let self, let nwListener else { return }
            switch state {
            case .ready:
                if let actual = nwListener.port?.rawValue {
                    self.readyCondition.lock()
                    if self.listener === nwListener {
                        self.port = actual
                        self.readyCondition.broadcast()
                    }
                    self.readyCondition.unlock()
                }
            case .failed, .cancelled:
                self.readyCondition.lock()
                if self.listener === nwListener {
                    self.listener = nil
                    self.port = 0
                    self.readyCondition.broadcast()
                }
                self.readyCondition.unlock()
            default:
                break
            }
        }
        nwListener.newConnectionHandler = { [weak self] conn in
            self?.handleConnection(conn)
        }
        nwListener.start(queue: queue)
    }

    func registerStreamUrl(config: SmbDvrConfig, cleanRelativePath: String) -> String? {
        start()
        readyCondition.lock()
        let deadline = Date().addingTimeInterval(0.75)
        while port == 0 && listener != nil && Date() < deadline {
            readyCondition.wait(until: deadline)
        }
        let p = port
        guard p != 0 else {
            readyCondition.unlock()
            return nil
        }
        let id = UUID().uuidString.replacingOccurrences(of: "-", with: "")
        let key = "\(token)/\(id)"
        while targetOrder.count >= Self.maxRegisteredRoutes {
            let eldest = targetOrder.removeFirst()
            targets.removeValue(forKey: eldest)
        }
        targets[key] = (config, cleanRelativePath)
        targetOrder.append(key)
        readyCondition.unlock()
        let ext = (cleanRelativePath as NSString).pathExtension.lowercased()
        let safeExt = ext.isEmpty || ext.contains("/") ? "ts" : ext
        return "http://127.0.0.1:\(p)/\(key)/stream.\(safeExt)"
    }

    func isRegisteredLoopbackUrl(_ url: URL) -> Bool {
        guard url.scheme?.lowercased() == "http", url.host == "127.0.0.1" else { return false }
        let comps = url.path.split(separator: "/").map(String.init)
        guard comps.count >= 2 else { return false }
        let key = "\(comps[0])/\(comps[1])"
        readyCondition.lock()
        let activePort = port
        let matches = activePort != 0 && url.port == Int(activePort) &&
            AppleNetworkAddressPolicy.constantTimeEqual(comps[0], token) &&
            targets[key] != nil
        readyCondition.unlock()
        return matches
    }

    func revokeStreamUrl(_ urlString: String) {
        guard let url = URL(string: urlString) else { return }
        let comps = url.path.split(separator: "/").map(String.init)
        guard comps.count >= 2 else { return }
        let key = "\(comps[0])/\(comps[1])"
        readyCondition.lock()
        targets.removeValue(forKey: key)
        targetOrder.removeAll { $0 == key }
        readyCondition.unlock()
    }

    private func tryAcquireStreamSlot() -> Bool {
        readyCondition.lock()
        defer { readyCondition.unlock() }
        guard activeStreams < Self.maxConcurrentStreams else { return false }
        activeStreams += 1
        return true
    }

    private func releaseStreamSlot() {
        readyCondition.lock()
        activeStreams = max(0, activeStreams - 1)
        readyCondition.unlock()
    }

    private func handleConnection(_ conn: NWConnection) {
        let taskBox = LockedBox<Task<Void, Never>>()
        conn.stateUpdateHandler = { state in
            switch state {
            case .cancelled, .failed:
                taskBox.get()?.cancel()
            default:
                break
            }
        }
        conn.start(queue: queue)
        var headerBuf = Data()
        let finishedBox = LockedBox<Bool>(false)
        let headerTimeout = DispatchWorkItem { [weak conn] in
            guard finishedBox.get() != true else { return }
            finishedBox.set(true)
            conn?.cancel()
        }
        queue.asyncAfter(deadline: .now() + Self.headerReadTimeoutSeconds, execute: headerTimeout)

        func readMoreHeaders() {
            conn.receive(minimumIncompleteLength: 1, maximumLength: 4096) { [weak self] data, _, isComplete, error in
                guard let self else {
                    headerTimeout.cancel()
                    conn.cancel()
                    return
                }
                if finishedBox.get() == true { return }
                if let error {
                    _ = error
                    finishedBox.set(true)
                    headerTimeout.cancel()
                    conn.cancel()
                    return
                }
                if let data, !data.isEmpty {
                    headerBuf.append(data)
                }
                if headerBuf.count > Self.maxHeaderBytes {
                    finishedBox.set(true)
                    headerTimeout.cancel()
                    let resp = "HTTP/1.1 431 Request Header Fields Too Large\r\nConnection: close\r\n\r\n"
                    conn.send(content: Data(resp.utf8), completion: .contentProcessed { _ in conn.cancel() })
                    return
                }
                let headerEndMarker = Data("\r\n\r\n".utf8)
                if headerBuf.range(of: headerEndMarker) == nil {
                    if isComplete {
                        finishedBox.set(true)
                        headerTimeout.cancel()
                        conn.cancel()
                        return
                    }
                    readMoreHeaders()
                    return
                }
                finishedBox.set(true)
                headerTimeout.cancel()
                self.dispatchParsedRequest(conn: conn, headerData: headerBuf, taskBox: taskBox)
            }
        }
        readMoreHeaders()
    }

    private func dispatchParsedRequest(
        conn: NWConnection,
        headerData: Data,
        taskBox: LockedBox<Task<Void, Never>>
    ) {
        guard let raw = String(data: headerData, encoding: .utf8) else {
            conn.cancel()
            return
        }
        let headerBlock = raw.components(separatedBy: "\r\n\r\n").first ?? raw
        let lines = headerBlock.components(separatedBy: "\r\n")
        guard let requestLine = lines.first?.split(separator: " "), requestLine.count >= 2 else {
            conn.cancel()
            return
        }
        let method = String(requestLine[0]).uppercased()
        let rawTarget = String(requestLine[1])
        let pathOnly = rawTarget.split(separator: "?", maxSplits: 1).first.map(String.init) ?? rawTarget
        let reqPath = pathOnly.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        let comps = reqPath.split(separator: "/").map(String.init)
        guard comps.count >= 2, AppleNetworkAddressPolicy.constantTimeEqual(comps[0], token) else {
            conn.send(content: Data("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".utf8), completion: .contentProcessed { _ in
                conn.cancel()
            })
            return
        }
        let key = "\(token)/\(comps[1])"
        readyCondition.lock()
        let entry = targets[key]
        readyCondition.unlock()

        guard let entry, (method == "GET" || method == "HEAD") else {
            let status = entry == nil ? "404 Not Found" : "405 Method Not Allowed"
            conn.send(content: Data("HTTP/1.1 \(status)\r\nConnection: close\r\n\r\n".utf8), completion: .contentProcessed { _ in
                conn.cancel()
            })
            return
        }
        guard tryAcquireStreamSlot() else {
            let busy = "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 1\r\nConnection: close\r\n\r\n"
            conn.send(content: Data(busy.utf8), completion: .contentProcessed { _ in
                conn.cancel()
            })
            return
        }
        let rangeHeader = lines.dropFirst().first(where: { $0.lowercased().hasPrefix("range:") })?
            .split(separator: ":", maxSplits: 1)
            .last?
            .trimmingCharacters(in: .whitespaces)
        let configBox = UncheckedSendable(value: entry.config)
        let cleanPath = entry.cleanPath
        let streamTask = Task.detached(priority: .userInitiated) {
            defer { self.releaseStreamSlot() }
            await self.streamFromSmb(
                conn: conn,
                method: method,
                config: configBox.value,
                cleanPath: cleanPath,
                rangeHeader: rangeHeader
            )
        }
        taskBox.set(streamTask)
        if Self.isConnectionClosed(conn) {
            streamTask.cancel()
        }
    }

    private static func isConnectionClosed(_ conn: NWConnection) -> Bool {
        switch conn.state {
        case .cancelled, .failed:
            return true
        default:
            return false
        }
    }

    private func streamFromSmb(
        conn: NWConnection,
        method: String,
        config: SmbDvrConfig,
        cleanPath: String,
        rangeHeader: String?
    ) async {
        guard let smbClient else {
            conn.cancel()
            return
        }
        var headersSent = false
        do {
            let (client, share) = try smbClient.makeClient(config: config, timeoutSeconds: 15.0)
            try await withTaskCancellationHandler {
                try Task.checkCancellation()
                _ = try await AppleSmbClient.connectShareEncryptedFirst(
                    client: client,
                    share: share,
                    allowFallback: config.allowUnencryptedSmb2Fallback
                )
                try Task.checkCancellation()
                let attrs = try await client.attributesOfItem(atPath: cleanPath)
                let fileSize = UInt64(max(0, (attrs[.fileSizeKey] as? NSNumber)?.int64Value ?? 0))

                var startOffset: UInt64 = 0
                var endInclusive: UInt64 = fileSize > 0 ? (fileSize - 1) : 0
                var isPartial = false

                if let rangeHeader {
                    let trimmedRange = rangeHeader.lowercased().trimmingCharacters(in: .whitespaces)
                    if fileSize == 0 && trimmedRange.hasPrefix("bytes=") {
                        headersSent = true
                        let hdr = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */0\r\nConnection: close\r\n\r\n"
                        try await Self.sendFinalAsync(conn: conn, data: Data(hdr.utf8))
                        conn.cancel()
                        return
                    }
                    if let parsed = ApplePlexSmbPathHelper.parseHttpByteRange(rangeHeader, fileSize: fileSize) {
                        if parsed.start >= fileSize {
                            headersSent = true
                            let hdr = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */\(fileSize)\r\nConnection: close\r\n\r\n"
                            try await Self.sendFinalAsync(conn: conn, data: Data(hdr.utf8))
                            conn.cancel()
                            return
                        }
                        startOffset = parsed.start
                        endInclusive = parsed.endInclusive
                        isPartial = true
                    }
                }

                let contentLength: UInt64 = fileSize == 0 ? 0 : (endInclusive - startOffset + 1)
                let contentType = ApplePlexSmbPathHelper.contentType(forPath: cleanPath)
                var hdr = isPartial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n"
                hdr += "Content-Type: \(contentType)\r\n"
                hdr += "Accept-Ranges: bytes\r\n"
                hdr += "Content-Length: \(contentLength)\r\n"
                if isPartial && fileSize > 0 {
                    hdr += "Content-Range: bytes \(startOffset)-\(endInclusive)/\(fileSize)\r\n"
                }
                hdr += "Connection: close\r\n\r\n"

                headersSent = true
                if method == "HEAD" || contentLength == 0 {
                    try await Self.sendFinalAsync(conn: conn, data: Data(hdr.utf8))
                    conn.cancel()
                    return
                }
                try await Self.sendAsync(conn: conn, data: Data(hdr.utf8))

                // Bounded 1 MiB sequential SMB read windows + staging buffer prevent unbounded client pipelining.
                var staging = SmbProxyChunkBuffer(flushThresholdBytes: 256 * 1024, maxBufferBytes: 1024 * 1024)
                var cursor = startOffset
                let rangeEnd = endInclusive + 1
                while cursor < rangeEnd {
                    if Task.isCancelled || Self.isConnectionClosed(conn) { break }
                    let windowEnd = min(rangeEnd, cursor + AppleSmbClient.smbReadWindowBytes)
                    var bytesReadInWindow: UInt64 = 0
                    for try await chunk in client.contents(atPath: cleanPath, range: cursor..<windowEnd) {
                        if Task.isCancelled || Self.isConnectionClosed(conn) { break }
                        if !chunk.isEmpty {
                            bytesReadInWindow += UInt64(chunk.count)
                            try await staging.append(chunk) { toSend in
                                try await Self.sendAsync(conn: conn, data: toSend)
                            }
                        }
                    }
                    if bytesReadInWindow == 0 {
                        break
                    }
                    cursor += bytesReadInWindow
                }
                if !Task.isCancelled && !Self.isConnectionClosed(conn) {
                    try await staging.drain { toSend in
                        try await Self.sendAsync(conn: conn, data: toSend)
                    }
                    try await Self.sendFinalAsync(conn: conn, data: nil)
                }
                conn.cancel()
            } onCancel: {
                client.disconnectShare(gracefully: false, completionHandler: nil)
            }
        } catch {
            if !headersSent {
                let errHdr = "HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n"
                conn.send(content: Data(errHdr.utf8), contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { _ in
                    conn.cancel()
                })
            } else {
                // Never inject a raw HTTP 502 status line into an already-streaming media body.
                conn.cancel()
            }
        }
    }

    private static func sendAsync(conn: NWConnection, data: Data) async throws {
        try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Void, Error>) in
            conn.send(content: data, completion: .contentProcessed { err in
                if let err {
                    cont.resume(throwing: err)
                } else {
                    cont.resume()
                }
            })
        }
    }

    private static func sendFinalAsync(conn: NWConnection, data: Data?) async throws {
        try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Void, Error>) in
            conn.send(content: data, contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { err in
                if let err {
                    cont.resume(throwing: err)
                } else {
                    cont.resume()
                }
            })
        }
    }
}
#endif

/// Pure path parser and SMB config resolver for Plex `plexsmb://shareName/relative/path` URIs.
enum ApplePlexSmbPathHelper {
    struct ParsedPlexSmbUri: Equatable {
        let share: String
        let relativePath: String
        let hostOverride: String?

        init(share: String, relativePath: String, hostOverride: String? = nil) {
            self.share = share
            self.relativePath = relativePath
            self.hostOverride = hostOverride
        }
    }

    /// Parses `plexsmb://shareName/relative/path`, rejecting empty shares, null bytes, or `..` path traversal.
    static func parse(plexSmbUri: String) -> ParsedPlexSmbUri? {
        let trimmed = plexSmbUri.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !trimmed.contains("\0") else { return nil }
        let lower = trimmed.lowercased()
        guard lower.hasPrefix("plexsmb://") else { return nil }
        let remainder = String(trimmed.dropFirst("plexsmb://".count))
            .replacingOccurrences(of: "\\", with: "/")
        let rawSegments = remainder.split(separator: "/", omittingEmptySubsequences: false).map(String.init)
        guard let rawShare = rawSegments.first?.trimmingCharacters(in: .whitespacesAndNewlines),
              !rawShare.isEmpty,
              rawShare != ".",
              rawShare != ".." else {
            return nil
        }
        let pathSegments = Array(rawSegments.dropFirst()).filter { !$0.isEmpty }
        guard !pathSegments.isEmpty else { return nil }
        if pathSegments.contains(where: { $0 == "." || $0 == ".." }) {
            return nil
        }
        let relPath = pathSegments.joined(separator: "/")
        guard !relPath.isEmpty else { return nil }
        return ParsedPlexSmbUri(share: rawShare, relativePath: relPath, hostOverride: nil)
    }

    /// Parses either `plexsmb://shareName/relPath` or `smb://host/shareName/relPath`.
    static func parseAnySmbUri(_ rawUri: String) -> ParsedPlexSmbUri? {
        if let plex = parse(plexSmbUri: rawUri) {
            return plex
        }
        let trimmed = rawUri.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !trimmed.contains("\0") else { return nil }
        let lower = trimmed.lowercased()
        guard lower.hasPrefix("smb://") else { return nil }
        let remainder = String(trimmed.dropFirst("smb://".count))
            .replacingOccurrences(of: "\\", with: "/")
        let rawSegments = remainder.split(separator: "/", omittingEmptySubsequences: false).map(String.init)
        guard rawSegments.count >= 3 else { return nil }
        let host = rawSegments[0].trimmingCharacters(in: .whitespacesAndNewlines)
        let share = rawSegments[1].trimmingCharacters(in: .whitespacesAndNewlines)
        guard !host.isEmpty, host != ".", host != "..",
              !share.isEmpty, share != ".", share != ".." else {
            return nil
        }
        let pathSegments = Array(rawSegments.dropFirst(2)).filter { !$0.isEmpty }
        guard !pathSegments.isEmpty, !pathSegments.contains(where: { $0 == "." || $0 == ".." }) else {
            return nil
        }
        return ParsedPlexSmbUri(share: share, relativePath: pathSegments.joined(separator: "/"), hostOverride: host)
    }

    /// Resolves a private LAN SMB host from `plexConfig.smbHostOverride` or `activeBaseUrl`
    /// (decoding Plex `192-168-0-10.<hash>.plex.direct` dashed IPv4 hostnames) and rejects non-LAN hosts.
    static func resolveLanHost(plexConfig: PlexConfig, activeBaseUrl: String, hostOverride: String? = nil) -> String? {
        let uriHost = hostOverride?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let override = plexConfig.smbHostOverride.trimmingCharacters(in: .whitespacesAndNewlines)
        let candidateHost: String
        if !uriHost.isEmpty {
            candidateHost = uriHost
        } else if !override.isEmpty {
            candidateHost = override
        } else if let url = URL(string: activeBaseUrl.trimmingCharacters(in: .whitespacesAndNewlines)),
                  let host = url.host?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !host.isEmpty {
            if let plexDirectIp = extractPlexDirectIpv4(fromHost: host) {
                candidateHost = plexDirectIp
            } else {
                candidateHost = host
            }
        } else {
            return nil
        }
        guard SmbRecordingStorage.shared.isAllowedLanSmbHost(host: candidateHost) else {
            return nil
        }
        return candidateHost
    }

    static func extractPlexDirectIpv4(fromHost host: String) -> String? {
        let lower = host.lowercased()
        guard lower.hasSuffix(".plex.direct") else { return nil }
        guard let firstLabel = lower.split(separator: ".").first else { return nil }
        let octets = firstLabel.split(separator: "-").map(String.init)
        guard octets.count == 4, octets.allSatisfy({ seg in
            guard let num = Int(seg), (0...255).contains(num) else { return false }
            return String(num) == seg
        }) else {
            return nil
        }
        return octets.joined(separator: ".")
    }

    static func buildSmbConfig(
        plexConfig: PlexConfig,
        shareName: String,
        activeBaseUrl: String,
        hostOverride: String? = nil
    ) -> SmbDvrConfig? {
        let cleanShare = shareName.trimmingCharacters(in: CharacterSet(charactersIn: "/\\ "))
        guard !cleanShare.isEmpty,
              let lanHost = resolveLanHost(plexConfig: plexConfig, activeBaseUrl: activeBaseUrl, hostOverride: hostOverride) else {
            return nil
        }
        return AppleModelBuilders.shared.makeSmbDvrConfig(
            enabled: true,
            host: lanHost,
            share: cleanShare,
            subdir: "",
            username: plexConfig.smbUsername,
            password: plexConfig.smbPassword,
            domain: plexConfig.smbDomain,
            allowUnencryptedSmb2Fallback: plexConfig.smbAllowUnencryptedSmb2Fallback
        )
    }

    static func parseHttpByteRange(_ header: String, fileSize: UInt64) -> (start: UInt64, endInclusive: UInt64)? {
        let lower = header.lowercased().trimmingCharacters(in: .whitespaces)
        guard lower.hasPrefix("bytes=") else { return nil }
        let spec = lower.dropFirst("bytes=".count).split(separator: ",").first?.trimmingCharacters(in: .whitespaces) ?? ""
        let parts = spec.split(separator: "-", omittingEmptySubsequences: false).map(String.init)
        guard parts.count == 2 else { return nil }
        if parts[0].isEmpty, let suffix = UInt64(parts[1]), suffix > 0 {
            guard fileSize > 0 else { return nil }
            let start = fileSize > suffix ? (fileSize - suffix) : 0
            return (start, fileSize - 1)
        }
        guard let start = UInt64(parts[0]) else { return nil }
        if parts[1].isEmpty {
            let end = fileSize > 0 ? (fileSize - 1) : start
            return (start, end)
        }
        guard let reqEnd = UInt64(parts[1]), reqEnd >= start else { return nil }
        let clampedEnd = fileSize > 0 ? min(reqEnd, fileSize - 1) : reqEnd
        return (start, clampedEnd)
    }

    static func contentType(forPath path: String) -> String {
        switch (path as NSString).pathExtension.lowercased() {
        case "mkv": return "video/x-matroska"
        case "mp4", "m4v": return "video/mp4"
        case "mov": return "video/quicktime"
        case "webm": return "video/webm"
        case "avi": return "video/x-msvideo"
        default: return "video/mp2t"
        }
    }
}
