import DialbirdCore
import Foundation
#if canImport(AMSMB2)
import Darwin
@_implementationOnly import SMB2
@_implementationOnly import SMB2.Raw
#endif

/// A server-side SMB share-deny open on the same lock path used by Windows and
/// Android. Every index operation uses this exact transport. libSMB2's low-level
/// client does not reconnect a failed context, so a writer that loses ownership
/// also loses its ability to publish.
final class AppleSmbExclusiveIndexConnection: @unchecked Sendable {
    struct LockOpenRequestSpec: Equatable, Sendable {
        let requested_oplock_level: UInt8
        let impersonation_level: UInt32
        let desired_access: UInt32
        let file_attributes: UInt32
        let share_access: UInt32
        let create_disposition: UInt32
        let create_options: UInt32
    }

    private static let operationTimeout: Int32 = 15
    private static let ioQueue = DispatchQueue(
        label: "com.dialbird.smb.exclusive-index-io",
        qos: .userInitiated,
        attributes: .concurrent
    )
    private static let workQueueKey = DispatchSpecificKey<ObjectIdentifier>()
    private let workQueue = DispatchQueue(
        label: "com.dialbird.smb.exclusive-index-conn",
        qos: .userInitiated
    )
    private let mutex = NSLock()
    private let fdLock = NSLock()
    private var rawContext: UnsafeMutableRawPointer?
    private var lockHandle: OpaquePointer?
    private var activeFd: Int32 = -1
    private var activeOpsCount = 0
    private var isClosed = false

    static func formatHostForConnect(_ host: String) -> String {
        let trimmed = host.trimmingCharacters(in: .whitespacesAndNewlines)
        return (trimmed.filter { $0 == ":" }.count > 1 && !trimmed.hasPrefix("[")) ? "[\(trimmed)]" : trimmed
    }

    /// Guest SMB sessions have no session key per MS-SMB2 and cannot satisfy mandatory signing.
    static func requiresMandatorySigning(forUser user: String) -> Bool {
        let trimmed = user.trimmingCharacters(in: .whitespacesAndNewlines)
        return !trimmed.isEmpty && trimmed.caseInsensitiveCompare("guest") != .orderedSame
    }

    /// This request intentionally matches SMBJ's FILE_OPEN_IF and denies
    /// read, write and delete sharing while the handle is held.
    static func lockOpenRequest() -> LockOpenRequestSpec {
        #if canImport(AMSMB2)
        return LockOpenRequestSpec(
            requested_oplock_level: UInt8(SMB2_OPLOCK_LEVEL_NONE),
            impersonation_level: UInt32(SMB2_IMPERSONATION_IMPERSONATION),
            desired_access: UInt32(SMB2_GENERIC_READ) | UInt32(SMB2_GENERIC_WRITE),
            file_attributes: UInt32(SMB2_FILE_ATTRIBUTE_NORMAL),
            share_access: 0,
            create_disposition: UInt32(SMB2_FILE_OPEN_IF),
            create_options: UInt32(SMB2_FILE_NON_DIRECTORY_FILE)
        )
        #else
        return LockOpenRequestSpec(
            requested_oplock_level: 0x00,
            impersonation_level: 0x0000_0002,
            desired_access: 0xC000_0000,
            file_attributes: 0x0000_0080,
            share_access: 0,
            create_disposition: 3,
            create_options: 0x0000_0040
        )
        #endif
    }

    static func isLockContention(_ status: UInt32) -> Bool {
        #if canImport(AMSMB2)
        switch status {
        case UInt32(SMB2_STATUS_SHARING_VIOLATION), UInt32(SMB2_STATUS_LOCK_NOT_GRANTED),
             UInt32(SMB2_STATUS_DELETE_PENDING):
            return true
        default:
            return false
        }
        #else
        switch status {
        case 0xC000_0043, 0xC000_0055, 0xC000_0056:
            return true
        default:
            return false
        }
        #endif
    }

    #if canImport(AMSMB2)
    private var context: UnsafeMutablePointer<smb2_context>? {
        get { rawContext?.assumingMemoryBound(to: smb2_context.self) }
        set { rawContext = newValue.map { UnsafeMutableRawPointer($0) } }
    }

    private init(context: UnsafeMutablePointer<smb2_context>) {
        self.rawContext = UnsafeMutableRawPointer(context)
        self.activeFd = smb2_get_fd(context)
        self.workQueue.setSpecific(key: Self.workQueueKey, value: ObjectIdentifier(self))
    }

    static func open(
        host: String,
        share: String,
        user: String,
        password: String,
        domain: String,
        requireEncryption: Bool,
        path: String,
        maxAttempts: Int
    ) async -> AppleSmbExclusiveIndexConnection? {
        // Offload blocking libsmb2 socket connect + mkdir off Swift's cooperative thread pool.
        let connected: AppleSmbExclusiveIndexConnection? = await withCheckedContinuation { cont in
            Self.ioQueue.async {
                // M07: Always try SMB3 encryption first; only retry seal=0 (with mandatory signing for non-guest auth users) when fallback is enabled.
                let formattedHost = Self.formatHostForConnect(host)
                let requireSigning = Self.requiresMandatorySigning(forUser: user)
                let attemptConnect: (Bool, Bool) -> UnsafeMutablePointer<smb2_context>? = { seal, requireSigning in
                    guard let context = smb2_init_context() else { return nil }
                    smb2_set_timeout(context, operationTimeout)
                    let secMode: UInt16 = requireSigning
                        ? (UInt16(SMB2_NEGOTIATE_SIGNING_ENABLED) | 0x0002)
                        : UInt16(SMB2_NEGOTIATE_SIGNING_ENABLED)
                    smb2_set_security_mode(context, secMode)
                    if requireSigning { smb2_set_sign(context, 1) }
                    smb2_set_authentication(context, Int32(SMB2_SEC_NTLMSSP.rawValue))
                    smb2_set_seal(context, seal ? 1 : 0)
                    smb2_set_user(context, user)
                    smb2_set_password(context, password)
                    smb2_set_domain(context, domain)
                    guard smb2_connect_share(context, formattedHost, share, user) == 0 else {
                        smb2_destroy_context(context)
                        return nil
                    }
                    return context
                }
                guard let context = attemptConnect(true, false) ?? (requireEncryption ? nil : attemptConnect(false, requireSigning)) else {
                    cont.resume(returning: nil)
                    return
                }
                let connection = AppleSmbExclusiveIndexConnection(context: context)
                do {
                    try ensureDirectory(context, path: (path as NSString).deletingLastPathComponent)
                } catch {
                    connection.close()
                    cont.resume(returning: nil)
                    return
                }
                cont.resume(returning: connection)
            }
        }
        guard let connection = connected else { return nil }

        let attempts = max(1, maxAttempts)
        for attempt in 0..<attempts {
            guard !Task.isCancelled else {
                connection.close()
                return nil
            }
            let outcome: LockOpen = await withCheckedContinuation { cont in
                connection.workQueue.async {
                    guard let ctx = connection.context else {
                        cont.resume(returning: .failed)
                        return
                    }
                    cont.resume(returning: connection.tryOpenLock(ctx, path: path))
                }
            }
            switch outcome {
            case .acquired:
                return connection
            case .busy:
                if attempt + 1 < attempts {
                    try? await Task.sleep(nanoseconds: UInt64(min(500, 100 + 100 * attempt)) * 1_000_000)
                }
            case .failed:
                connection.close()
                return nil
            }
        }
        connection.close()
        return nil
    }

    private enum LockOpen {
        case acquired
        case busy
        case failed
    }

    private static func makeRawLockOpenRequest() -> smb2_create_request {
        let spec = lockOpenRequest()
        var request = smb2_create_request()
        request.requested_oplock_level = spec.requested_oplock_level
        request.impersonation_level = spec.impersonation_level
        request.desired_access = spec.desired_access
        request.file_attributes = spec.file_attributes
        request.share_access = spec.share_access
        request.create_disposition = spec.create_disposition
        request.create_options = spec.create_options
        return request
    }

    private final class CreateReply {
        var status: UInt32?
        var handle: OpaquePointer?
    }

    private func tryOpenLock(_ context: UnsafeMutablePointer<smb2_context>, path: String) -> LockOpen {
        let response = CreateReply()
        defer { withExtendedLifetime(response) {} }
        let userData = Unmanaged.passUnretained(response).toOpaque()
        let pdu = path.withCString { name in
            var request = Self.makeRawLockOpenRequest()
            request.name = name
            return smb2_cmd_create_async(context, &request, { context, status, result, userData in
                guard let userData else { return }
                let response = Unmanaged<CreateReply>.fromOpaque(userData).takeUnretainedValue()
                response.status = UInt32(bitPattern: status)
                if status == 0, let context, let result {
                    var id = result.assumingMemoryBound(to: smb2_create_reply.self).pointee.file_id
                    response.handle = smb2_fh_from_file_id(context, &id)
                }
            }, userData)
        }
        guard let pdu else { return .failed }
        smb2_queue_pdu(context, pdu)
        let deadline = DispatchTime.now().uptimeNanoseconds + UInt64(Self.operationTimeout) * 1_000_000_000
        while response.status == nil {
            let fd = smb2_get_fd(context)
            if fd < 0 || DispatchTime.now().uptimeNanoseconds >= deadline {
                close()
                return .failed
            }
            var item = pollfd(fd: fd, events: Int16(truncatingIfNeeded: smb2_which_events(context)), revents: 0)
            let ready = Darwin.poll(&item, 1, 100)
            if ready < 0 && errno == EINTR { continue }
            if ready < 0 || smb2_service(context, Int32(item.revents)) < 0 {
                close()
                return .failed
            }
        }
        guard let status = response.status, status == 0, let handle = response.handle else {
            return response.status.map(Self.isLockContention) == true ? .busy : .failed
        }
        lockHandle = handle

        // A pre-upgrade Apple lease writes a token to the lock file and then
        // closes it. Refuse that marker even though the server open succeeded:
        // only an operator can establish that those writers are shut down.
        var attributes = smb2_stat_64()
        guard smb2_fstat(context, handle, &attributes) == 0, attributes.smb2_size == 0 else {
            close()
            return .failed
        }
        return .acquired
    }

    private func abortSocketIfOpen() {
        fdLock.lock()
        let fd = activeFd
        if fd >= 0 {
            _ = Darwin.shutdown(fd, SHUT_RDWR)
        }
        fdLock.unlock()
    }

    private func runOnWorkQueue<T: Sendable>(
        _ body: @escaping @Sendable (UnsafeMutablePointer<smb2_context>) throws -> T
    ) async throws -> T {
        try Task.checkCancellation()
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { cont in
                workQueue.async { [self] in
                    self.mutex.lock()
                    let closed = self.isClosed
                    let ctx = self.context
                    let hasLock = (self.lockHandle != nil)
                    if !closed, let ctx {
                        self.activeOpsCount += 1
                        self.mutex.unlock()
                        self.fdLock.lock()
                        self.activeFd = smb2_get_fd(ctx)
                        self.fdLock.unlock()
                    } else {
                        self.mutex.unlock()
                        cont.resume(throwing: POSIXError(.ENOTCONN))
                        return
                    }
                    defer {
                        self.mutex.lock()
                        self.activeOpsCount = max(0, self.activeOpsCount - 1)
                        self.mutex.unlock()
                    }
                    guard hasLock, smb2_get_fd(ctx) >= 0 else {
                        cont.resume(throwing: POSIXError(.ENOTCONN))
                        return
                    }
                    do {
                        let value = try body(ctx)
                        cont.resume(returning: value)
                    } catch {
                        cont.resume(throwing: error)
                    }
                }
            }
        } onCancel: { [weak self] in
            self?.abortSocketIfOpen()
        }
    }

    private static func ensureDirectory(_ context: UnsafeMutablePointer<smb2_context>, path: String) throws {
        var current = ""
        for segment in path.split(separator: "/") {
            current = current.isEmpty ? String(segment) : "\(current)/\(segment)"
            let status = smb2_mkdir(context, current)
            if status == 0 { continue }
            var attributes = smb2_stat_64()
            if smb2_stat(context, current, &attributes) == 0,
               attributes.smb2_type == UInt32(SMB2_TYPE_DIRECTORY) { continue }
            throw error(status)
        }
    }

    private static func error(_ result: Int32) -> POSIXError {
        POSIXError(POSIXErrorCode(rawValue: -result) ?? .EIO)
    }

    func makeFileOps() -> AppleSmbClient.SmbAtomicFileOps {
        AppleSmbClient.SmbAtomicFileOps(
            fileExists: { [self] path in
                try await runOnWorkQueue { context in
                    var attributes = smb2_stat_64()
                    let status = smb2_stat(context, path, &attributes)
                    if status == -ENOENT { return false }
                    guard status == 0 else { throw Self.error(status) }
                    return true
                }
            },
            readData: { [self] path, limit in try await read(path, limit: limit) },
            writeData: { [self] data, path in try await write(data, to: path) },
            moveItem: { [self] source, destination in
                try await runOnWorkQueue { context in
                    let result = smb2_rename(context, source, destination)
                    guard result == 0 else { throw Self.error(result) }
                }
            },
            removeItem: { [self] path in
                try await runOnWorkQueue { context in
                    let result = smb2_unlink(context, path)
                    guard result == 0 else { throw Self.error(result) }
                }
            }
        )
    }

    private func read(_ path: String, limit: UInt64) async throws -> Data {
        try await runOnWorkQueue { context in
            var attributes = smb2_stat_64()
            let stat = smb2_stat(context, path, &attributes)
            guard stat == 0 else { throw Self.error(stat) }
            guard let file = smb2_open(context, path, O_RDONLY) else { throw POSIXError(.EIO) }
            defer { _ = smb2_close(context, file) }
            let chunkSize = max(1, min(64 * 1024, Int(smb2_get_max_read_size(context))))
            var chunk = [UInt8](repeating: 0, count: chunkSize)
            var data = Data()
            while UInt64(data.count) < limit {
                let length = UInt32(min(UInt64(chunkSize), limit - UInt64(data.count)))
                let offset = UInt64(data.count)
                let result = chunk.withUnsafeMutableBufferPointer {
                    smb2_pread(context, file, $0.baseAddress, length, offset)
                }
                guard result >= 0, UInt32(result) <= length else { throw POSIXError(.EIO) }
                if result == 0 { break }
                data.append(contentsOf: chunk.prefix(Int(result)))
            }
            return data
        }
    }

    private func write(_ data: Data, to path: String) async throws {
        try await runOnWorkQueue { context in
            guard let file = smb2_open(context, path, O_WRONLY | O_CREAT | O_EXCL) else {
                throw POSIXError(.EIO)
            }
            var fileIsOpen = true
            defer {
                if fileIsOpen { _ = smb2_close(context, file) }
            }
            let chunkSize = max(1, min(64 * 1024, Int(smb2_get_max_write_size(context))))
            try data.withUnsafeBytes { bytes in
                guard let base = bytes.bindMemory(to: UInt8.self).baseAddress else { return }
                var offset = 0
                while offset < bytes.count {
                    let length = UInt32(min(chunkSize, bytes.count - offset))
                    let result = smb2_pwrite(context, file, base.advanced(by: offset), length, UInt64(offset))
                    guard result > 0, UInt32(result) <= length else { throw POSIXError(.EIO) }
                    offset += Int(result)
                }
            }
            let syncResult = smb2_fsync(context, file)
            guard syncResult == 0 else { throw Self.error(syncResult) }
            let closeResult = smb2_close(context, file)
            fileIsOpen = false
            guard closeResult == 0 else { throw Self.error(closeResult) }
        }
    }

    private func destroyContextOnWorkQueue(graceful: Bool) {
        mutex.lock()
        let raw = context
        let handle = lockHandle
        context = nil
        lockHandle = nil
        isClosed = true
        mutex.unlock()
        guard let raw else { return }
        if graceful, let handle, smb2_get_fd(raw) >= 0 {
            _ = smb2_close(raw, handle)
        }
        fdLock.lock()
        activeFd = -1
        fdLock.unlock()
        // Closing the SMB session also releases the server's exclusive lock
        // after a broken connection. The lock file itself is left in place.
        smb2_destroy_context(raw)
    }

    func close() {
        mutex.lock()
        if isClosed {
            mutex.unlock()
            return
        }
        isClosed = true
        let hasInFlight = (activeOpsCount > 0)
        mutex.unlock()

        if DispatchQueue.getSpecific(key: Self.workQueueKey) == ObjectIdentifier(self) {
            destroyContextOnWorkQueue(graceful: !hasInFlight)
            return
        }
        if hasInFlight {
            // Wake any stuck libsmb2 syscall without blocking the caller on a stalled socket.
            abortSocketIfOpen()
            workQueue.async { [self] in
                self.destroyContextOnWorkQueue(graceful: false)
            }
            return
        }
        let done = DispatchSemaphore(value: 0)
        workQueue.async { [self] in
            self.destroyContextOnWorkQueue(graceful: true)
            done.signal()
        }
        if done.wait(timeout: .now() + 2.0) == .timedOut {
            abortSocketIfOpen()
        }
    }
    #else
    func close() {}
    #endif

    deinit {
        #if canImport(AMSMB2)
        destroyContextOnWorkQueue(graceful: false)
        #endif
    }
}
