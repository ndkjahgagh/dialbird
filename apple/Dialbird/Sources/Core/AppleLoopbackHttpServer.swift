import Foundation
import Network

/// Shared loopback-only (`127.0.0.1`) HTTP/1.1 `NWListener` + bounded header reader + active-connection
/// tracker reused by `AppleOriginBoundAuthProxy` and `CompanionLoopbackProxy` (`CR-6` / `A-MOD-2`).
final class AppleLoopbackHttpServer: @unchecked Sendable {
    struct ParsedRequest: Sendable {
        let method: String
        let rawTarget: String
        let lines: [String]
        let rawHeaderData: Data

        func headerValue(_ lowercasedName: String) -> String? {
            let prefix = "\(lowercasedName):"
            for line in lines.dropFirst() {
                if line.lowercased().hasPrefix(prefix) {
                    return String(line.dropFirst(prefix.count)).trimmingCharacters(in: .whitespaces)
                }
            }
            return nil
        }
    }

    let queue: DispatchQueue
    private let maxHeaderBytes: Int
    private let headerReadTimeoutSec: TimeInterval
    private let maxConcurrentConnections: Int?
    private let onRequest: (NWConnection, ObjectIdentifier, Data) -> Void
    private let onConnectionClosed: ((ObjectIdentifier) -> Void)?

    private let condition = NSCondition()
    private var listener: NWListener?
    private var boundPort: UInt16 = 0
    private var isStopped = false
    private var activeConnections: [ObjectIdentifier: NWConnection] = [:]

    init(
        queueLabel: String,
        qos: DispatchQoS = .userInitiated,
        maxHeaderBytes: Int = 64 * 1024,
        headerReadTimeoutSec: TimeInterval = 5.0,
        maxConcurrentConnections: Int? = nil,
        onConnectionClosed: ((ObjectIdentifier) -> Void)? = nil,
        onRequest: @escaping (NWConnection, ObjectIdentifier, Data) -> Void
    ) {
        self.queue = DispatchQueue(label: queueLabel, qos: qos)
        self.maxHeaderBytes = max(1024, maxHeaderBytes)
        self.headerReadTimeoutSec = max(0.5, headerReadTimeoutSec)
        self.maxConcurrentConnections = maxConcurrentConnections
        self.onConnectionClosed = onConnectionClosed
        self.onRequest = onRequest
    }

    deinit {
        stop()
    }

    var currentPort: UInt16 {
        condition.lock()
        defer { condition.unlock() }
        return isStopped ? 0 : boundPort
    }

    var stopped: Bool {
        condition.lock()
        defer { condition.unlock() }
        return isStopped
    }

    func start() {
        condition.lock()
        guard !isStopped, listener == nil else {
            condition.unlock()
            return
        }
        let params = NWParameters.tcp
        params.requiredLocalEndpoint = NWEndpoint.hostPort(host: "127.0.0.1", port: .any)
        guard let nwListener = try? NWListener(using: params) else {
            condition.unlock()
            return
        }
        listener = nwListener
        condition.unlock()

        nwListener.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            switch state {
            case .ready:
                let actual = nwListener.port?.rawValue ?? 0
                self.condition.lock()
                let alreadyStopped = self.isStopped
                if !alreadyStopped && self.listener === nwListener {
                    self.boundPort = actual
                }
                self.condition.broadcast()
                self.condition.unlock()
                if alreadyStopped {
                    nwListener.cancel()
                }
            case .failed, .cancelled:
                self.condition.lock()
                if self.listener === nwListener {
                    self.listener = nil
                    self.boundPort = 0
                }
                self.condition.broadcast()
                self.condition.unlock()
            default:
                break
            }
        }
        nwListener.newConnectionHandler = { [weak self] conn in
            self?.handleConnection(conn)
        }
        nwListener.start(queue: queue)
    }

    /// Ensures the loopback listener is started and waits up to `timeoutSeconds` for a bound port.
    func ensureBoundPort(timeoutSeconds: TimeInterval = 5.0) -> UInt16 {
        start()
        let deadline = Date().addingTimeInterval(max(0.1, timeoutSeconds))
        condition.lock()
        while !isStopped && boundPort == 0 && listener != nil {
            if !condition.wait(until: deadline) {
                break
            }
        }
        let p = isStopped ? 0 : boundPort
        condition.unlock()
        return p
    }

    func stop() {
        condition.lock()
        isStopped = true
        let activeListener = listener
        listener = nil
        boundPort = 0
        let conns = Array(activeConnections.values)
        activeConnections.removeAll()
        condition.broadcast()
        condition.unlock()

        activeListener?.cancel()
        conns.forEach { $0.cancel() }
    }

    static func sendErrorAndClose(
        conn: NWConnection,
        status: String,
        extraHeaders: String = ""
    ) {
        let extra = extraHeaders.isEmpty ? "" : "\(extraHeaders)\r\n"
        let payload = Data("HTTP/1.1 \(status)\r\n\(extra)Connection: close\r\nContent-Length: 0\r\n\r\n".utf8)
        conn.send(content: payload, contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { _ in
            conn.cancel()
        })
    }

    static func parseRequest(from headerData: Data) -> ParsedRequest? {
        guard let raw = String(data: headerData, encoding: .utf8) else { return nil }
        let lines = raw.components(separatedBy: "\r\n")
        guard let requestLine = lines.first?.split(separator: " ", omittingEmptySubsequences: true),
              requestLine.count >= 2 else {
            return nil
        }
        return ParsedRequest(
            method: String(requestLine[0]).uppercased(),
            rawTarget: String(requestLine[1]),
            lines: lines,
            rawHeaderData: headerData
        )
    }

    private func handleConnection(_ conn: NWConnection) {
        let connId = ObjectIdentifier(conn)
        condition.lock()
        if isStopped {
            condition.unlock()
            conn.cancel()
            return
        }
        if let cap = maxConcurrentConnections, activeConnections.count >= cap {
            condition.unlock()
            conn.start(queue: queue)
            Self.sendErrorAndClose(conn: conn, status: "503 Service Unavailable", extraHeaders: "Retry-After: 1")
            return
        }
        activeConnections[connId] = conn
        condition.unlock()

        conn.stateUpdateHandler = { [weak self] state in
            switch state {
            case .cancelled, .failed:
                self?.removeTrackedConnection(connId)
            default:
                break
            }
        }
        conn.start(queue: queue)
        let timeoutWork = DispatchWorkItem { [weak conn] in
            conn?.cancel()
        }
        queue.asyncAfter(deadline: .now() + headerReadTimeoutSec, execute: timeoutWork)
        receiveHeaderBlock(conn: conn, connId: connId, accumulated: Data(), timeoutWork: timeoutWork)
    }

    private func removeTrackedConnection(_ connId: ObjectIdentifier) {
        condition.lock()
        activeConnections.removeValue(forKey: connId)
        condition.unlock()
        onConnectionClosed?(connId)
    }

    private func receiveHeaderBlock(
        conn: NWConnection,
        connId: ObjectIdentifier,
        accumulated: Data,
        timeoutWork: DispatchWorkItem
    ) {
        let delimiter = Data("\r\n\r\n".utf8)
        let readChunk = min(16 * 1024, maxHeaderBytes)
        conn.receive(minimumIncompleteLength: 1, maximumLength: readChunk) { [weak self] data, _, isComplete, error in
            guard let self else {
                timeoutWork.cancel()
                conn.cancel()
                return
            }
            if error != nil {
                timeoutWork.cancel()
                conn.cancel()
                return
            }
            var buffer = accumulated
            if let data {
                buffer.append(data)
            }
            if buffer.count > self.maxHeaderBytes {
                timeoutWork.cancel()
                Self.sendErrorAndClose(conn: conn, status: "431 Request Header Fields Too Large")
                return
            }
            if let range = buffer.range(of: delimiter) {
                timeoutWork.cancel()
                self.onRequest(conn, connId, Data(buffer[..<range.lowerBound]))
                return
            }
            if isComplete {
                timeoutWork.cancel()
                conn.cancel()
                return
            }
            self.receiveHeaderBlock(conn: conn, connId: connId, accumulated: buffer, timeoutWork: timeoutWork)
        }
    }
}
