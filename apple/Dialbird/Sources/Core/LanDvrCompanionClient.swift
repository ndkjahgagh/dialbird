import Foundation
import CryptoKit
import Network
import Security
import DialbirdCore

struct CompanionServerRecord: Codable, Equatable, Identifiable {
    var id: String { "\(host):\(port)" }
    var host: String
    var port: Int
    var friendlyName: String
    var serverFingerprint: String
    var bearerToken: String
    var clientId: String
}

struct CompanionStatusResponse: Codable {
    var ok: Bool
    var packaged: Bool = false
    var activeCount: Int = 0
    var scheduledCount: Int = 0
    var serverFingerprint: String = ""
}

struct CompanionRecordingItem: Codable, Identifiable, Equatable {
    var id: String
    var channelId: String
    var sourceId: String
    var channelTitle: String
    var title: String
    var startMs: Int64
    var endMs: Int64
    var status: String
    var detail: String
    var smbRelativePath: String? = nil
    var localBytes: Int64 = 0
    var streamReady: Bool = false
}

struct DiscoveredCompanionServer: Identifiable, Equatable {
    var id: String { "\(host):\(port)" }
    var name: String
    var host: String
    var port: Int
}

private struct CompanionPairPayload: Encodable {
    var label: String
    var pairSecret: String
}

private struct CompanionPairReply: Decodable {
    var ok: Bool
    var clientId: String
    var bearerToken: String
    var serverFingerprint: String
}

private struct CompanionSchedulePayload: Encodable {
    var id: String?
    var channelId: String
    var sourceId: String
    var channelTitle: String
    var groupKey: String
    var feedKey: String
    var title: String
    var startMs: Int64
    var endMs: Int64
    var prePaddingMinutes: Int
    var postPaddingMinutes: Int
    var originDevice: String
}

/// Pinned-TLS + Bearer client for Dialbird's Windows Desktop LAN DVR Companion (`:dvr-agent`),
/// enabling iPhone, iPad, and Apple TV to schedule closed-app recordings onto a Windows PC / NAS.
final class LanDvrCompanionClient: NSObject {
    static let keychainKey = "dialbird.lan_companion_server_v1"
    static let bonjourServiceType = "_dialbird-dvr._tcp."

    private let keychain: AppleKeychainStore
    private let lock = NSLock()
    private var pairedServer: CompanionServerRecord?
    private var loopbackProxy: CompanionLoopbackStreamProxy?

    init(keychain: AppleKeychainStore) {
        self.keychain = keychain
        super.init()
        if let raw = keychain.getString(key: Self.keychainKey),
           let data = raw.data(using: .utf8),
           let decoded = try? JSONDecoder().decode(CompanionServerRecord.self, from: data) {
            self.pairedServer = decoded
        }
    }

    var currentServer: CompanionServerRecord? {
        lock.lock()
        defer { lock.unlock() }
        return pairedServer
    }

    func unpair() {
        lock.lock()
        pairedServer = nil
        lock.unlock()
        keychain.setString(key: Self.keychainKey, value: nil)
        loopbackProxy?.stop()
        loopbackProxy = nil
    }

    func probe(host: String, port: Int = 44789) async throws -> String {
        let normalizedHost = host.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !normalizedHost.isEmpty, port > 0 && port <= 65535 else {
            throw NSError(domain: "LanCompanion", code: -1, userInfo: [NSLocalizedDescriptionKey: "Invalid Companion host or port"])
        }
        guard let url = URL(string: "https://\(normalizedHost):\(port)/api/dvr/probe") else {
            throw NSError(domain: "LanCompanion", code: -2)
        }
        let delegate = CompanionPinnedSessionDelegate(expectedFingerprintHex: nil)
        let session = URLSession(configuration: .ephemeral, delegate: delegate, delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        var req = URLRequest(url: url, timeoutInterval: 6)
        req.httpMethod = "GET"
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse, http.statusCode == 200 else {
            throw NSError(domain: "LanCompanion", code: -3, userInfo: [NSLocalizedDescriptionKey: "Probe failed"])
        }
        if let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
           let fp = json["fingerprint"] as? String, !fp.isEmpty {
            return fp
        }
        if let observed = delegate.observedFingerprintHex, !observed.isEmpty {
            return observed
        }
        throw NSError(domain: "LanCompanion", code: -4, userInfo: [NSLocalizedDescriptionKey: "Missing server fingerprint"])
    }

    @discardableResult
    func pair(
        host: String,
        port: Int = 44789,
        pairingSecret: String,
        expectedFingerprint: String,
        friendlyName: String = "",
        deviceLabel: String = "Apple Device"
    ) async throws -> CompanionServerRecord {
        let normalizedHost = host.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanPin = expectedFingerprint.replacingOccurrences(of: ":", with: "")
            .replacingOccurrences(of: " ", with: "")
            .uppercased()
        guard cleanPin.count >= 32 else {
            throw NSError(domain: "LanCompanion", code: -5, userInfo: [NSLocalizedDescriptionKey: "Expected server fingerprint must be at least 32 hex chars"])
        }
        guard let url = URL(string: "https://\(normalizedHost):\(port)/api/dvr/pair") else {
            throw NSError(domain: "LanCompanion", code: -2)
        }
        let delegate = CompanionPinnedSessionDelegate(expectedFingerprintHex: cleanPin)
        let session = URLSession(configuration: .ephemeral, delegate: delegate, delegateQueue: nil)
        defer { session.invalidateAndCancel() }

        var req = URLRequest(url: url, timeoutInterval: 8)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue(pairingSecret, forHTTPHeaderField: "x-dialbird-pair-secret")
        req.httpBody = try JSONEncoder().encode(
            CompanionPairPayload(label: deviceLabel, pairSecret: pairingSecret)
        )
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else {
            throw NSError(domain: "LanCompanion", code: -6)
        }
        guard http.statusCode == 200 else {
            throw NSError(domain: "LanCompanion", code: http.statusCode, userInfo: [NSLocalizedDescriptionKey: "Pairing rejected (HTTP \(http.statusCode))"])
        }
        let reply = try JSONDecoder().decode(CompanionPairReply.self, from: data)
        let record = CompanionServerRecord(
            host: normalizedHost,
            port: port,
            friendlyName: friendlyName.isEmpty ? normalizedHost : friendlyName,
            serverFingerprint: reply.serverFingerprint.isEmpty ? cleanPin : reply.serverFingerprint,
            bearerToken: reply.bearerToken,
            clientId: reply.clientId
        )
        if let raw = try? JSONEncoder().encode(record), let str = String(data: raw, encoding: .utf8) {
            keychain.setString(key: Self.keychainKey, value: str)
        }
        lock.lock()
        pairedServer = record
        lock.unlock()
        return record
    }

    func fetchStatus() async throws -> CompanionStatusResponse {
        guard let server = currentServer else {
            throw NSError(domain: "LanCompanion", code: -10, userInfo: [NSLocalizedDescriptionKey: "Not paired"])
        }
        let (data, _) = try await authorizedRequest(server: server, path: "/api/dvr/status", method: "GET")
        return try JSONDecoder().decode(CompanionStatusResponse.self, from: data)
    }

    func fetchRecordings() async throws -> [CompanionRecordingItem] {
        guard let server = currentServer else {
            throw NSError(domain: "LanCompanion", code: -10, userInfo: [NSLocalizedDescriptionKey: "Not paired"])
        }
        let (data, _) = try await authorizedRequest(server: server, path: "/api/dvr/recordings", method: "GET")
        return try JSONDecoder().decode([CompanionRecordingItem].self, from: data)
    }

    func scheduleRecording(item: Recording, originDevice: String) async throws -> CompanionRecordingItem {
        guard let server = currentServer else {
            throw NSError(domain: "LanCompanion", code: -10, userInfo: [NSLocalizedDescriptionKey: "Not paired"])
        }
        let payload = CompanionSchedulePayload(
            id: item.id,
            channelId: item.channelId,
            sourceId: item.sourceId,
            channelTitle: item.channelTitle,
            groupKey: item.groupKey,
            feedKey: item.feedKey,
            title: item.title,
            startMs: item.startMs,
            endMs: item.endMs,
            prePaddingMinutes: Int(item.prePaddingMinutes),
            postPaddingMinutes: Int(item.postPaddingMinutes),
            originDevice: originDevice
        )
        let body = try JSONEncoder().encode(payload)
        let (data, _) = try await authorizedRequest(server: server, path: "/api/dvr/recordings/schedule", method: "POST", body: body)
        return try JSONDecoder().decode(CompanionRecordingItem.self, from: data)
    }

    func cancelRecording(id: String) async throws {
        guard let server = currentServer else { return }
        _ = try await authorizedRequest(server: server, path: "/api/dvr/recordings/\(id)/cancel", method: "POST")
    }

    func deleteRecording(id: String) async throws {
        guard let server = currentServer else { return }
        _ = try await authorizedRequest(server: server, path: "/api/dvr/recordings/\(id)", method: "DELETE")
    }

    /// Starts or returns a localhost loopback proxy URL that authenticates with the Windows PC
    /// using the pinned TLS certificate + Bearer token so AVPlayer/MPVKit can stream seamlessly.
    func playbackLoopbackUrl(recordingId: String, partIndex: Int = 0) -> String? {
        guard let server = currentServer else { return nil }
        if loopbackProxy == nil {
            loopbackProxy = CompanionLoopbackStreamProxy()
            loopbackProxy?.start()
        }
        return loopbackProxy?.registerStreamUrl(server: server, recordingId: recordingId, partIndex: partIndex)
    }

    /// Discovers Windows LAN DVR Companion instances advertised on Bonjour (`_dialbird-dvr._tcp.`).
    func discoverCompanionServers(timeoutSec: TimeInterval = 2.5) async -> [DiscoveredCompanionServer] {
        await withCheckedContinuation { continuation in
            let browser = BonjourServiceDiscovery(serviceType: Self.bonjourServiceType, timeoutSec: timeoutSec) { found in
                continuation.resume(returning: found)
            }
            browser.start()
        }
    }

    private func authorizedRequest(
        server: CompanionServerRecord,
        path: String,
        method: String,
        body: Data? = nil
    ) async throws -> (Data, HTTPURLResponse) {
        guard let url = URL(string: "https://\(server.host):\(server.port)\(path)") else {
            throw NSError(domain: "LanCompanion", code: -2)
        }
        let delegate = CompanionPinnedSessionDelegate(expectedFingerprintHex: server.serverFingerprint)
        let session = URLSession(configuration: .ephemeral, delegate: delegate, delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        var req = URLRequest(url: url, timeoutInterval: 10)
        req.httpMethod = method
        req.setValue("Bearer \(server.bearerToken)", forHTTPHeaderField: "Authorization")
        if let body {
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.httpBody = body
        }
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else {
            throw NSError(domain: "LanCompanion", code: -6)
        }
        guard (200...299).contains(http.statusCode) else {
            throw NSError(domain: "LanCompanion", code: http.statusCode, userInfo: [NSLocalizedDescriptionKey: "Companion HTTP \(http.statusCode)"])
        }
        return (data, http)
    }
}

final class CompanionPinnedSessionDelegate: NSObject, URLSessionDelegate {
    private let expectedNormalizedHex: String?
    private let lock = NSLock()
    private(set) var observedFingerprintHex: String?

    init(expectedFingerprintHex: String?) {
        if let expectedFingerprintHex {
            let norm = expectedFingerprintHex.filter { $0.isHexDigit }.uppercased()
            self.expectedNormalizedHex = norm.isEmpty ? nil : norm
        } else {
            self.expectedNormalizedHex = nil
        }
        super.init()
    }

    func urlSession(
        _ session: URLSession,
        didReceive challenge: URLAuthenticationChallenge,
        completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
    ) {
        guard challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust,
              let trust = challenge.protectionSpace.serverTrust,
              let chain = SecTrustCopyCertificateChain(trust) as? [SecCertificate],
              let leaf = chain.first else {
            completionHandler(.cancelAuthenticationChallenge, nil)
            return
        }
        let der = SecCertificateCopyData(leaf) as Data
        let digest = SHA256.hash(data: der)
        let hex = digest.map { String(format: "%02X", $0) }.joined()
        lock.lock()
        observedFingerprintHex = hex
        lock.unlock()

        if let expected = expectedNormalizedHex {
            guard expected.count >= 32, hex.hasPrefix(expected) || expected.hasPrefix(hex) else {
                completionHandler(.cancelAuthenticationChallenge, nil)
                return
            }
        }
        completionHandler(.useCredential, URLCredential(trust: trust))
    }
}

private final class BonjourServiceDiscovery: NSObject, NetServiceBrowserDelegate, NetServiceDelegate {
    private let browser = NetServiceBrowser()
    private let serviceType: String
    private let timeoutSec: TimeInterval
    private let completion: ([DiscoveredCompanionServer]) -> Void
    private var resolving: [NetService] = []
    private var discovered: [DiscoveredCompanionServer] = []
    private var finished = false
    private let lock = NSLock()

    init(serviceType: String, timeoutSec: TimeInterval, completion: @escaping ([DiscoveredCompanionServer]) -> Void) {
        self.serviceType = serviceType
        self.timeoutSec = timeoutSec
        self.completion = completion
        super.init()
    }

    func start() {
        DispatchQueue.main.async {
            self.browser.delegate = self
            self.browser.searchForServices(ofType: self.serviceType, inDomain: "local.")
            DispatchQueue.main.asyncAfter(deadline: .now() + self.timeoutSec) {
                self.finish()
            }
        }
    }

    func netServiceBrowser(_ browser: NetServiceBrowser, didFind service: NetService, moreComing: Bool) {
        service.delegate = self
        resolving.append(service)
        service.resolve(withTimeout: 2.0)
    }

    func netServiceDidResolveAddress(_ sender: NetService) {
        let host = sender.hostName?.trimmingCharacters(in: CharacterSet(charactersIn: ".")) ?? ""
        let port = sender.port
        guard !host.isEmpty, port > 0 else { return }
        lock.lock()
        if !discovered.contains(where: { $0.host == host && $0.port == port }) {
            discovered.append(DiscoveredCompanionServer(name: sender.name, host: host, port: port))
        }
        lock.unlock()
    }

    private func finish() {
        lock.lock()
        if finished {
            lock.unlock()
            return
        }
        finished = true
        let snapshot = discovered
        lock.unlock()
        browser.stop()
        resolving.forEach { $0.stop() }
        resolving.removeAll()
        completion(snapshot)
    }
}

/// Loopback-only HTTP relay on 127.0.0.1 translating unauthenticated local player Range requests
/// into certificate-fingerprint-pinned + Bearer-authenticated HTTPS requests to the Windows PC.
private final class CompanionLoopbackStreamProxy {
    private var listener: NWListener?
    private let queue = DispatchQueue(label: "com.dialbird.companion.proxy")
    private var port: UInt16 = 0
    private let token = UUID().uuidString.replacingOccurrences(of: "-", with: "")
    private var targets: [String: (server: CompanionServerRecord, recordingId: String, partIndex: Int)] = [:]
    private let lock = NSLock()

    func start() {
        guard listener == nil else { return }
        let params = NWParameters.tcp
        params.requiredLocalEndpoint = NWEndpoint.hostPort(host: "127.0.0.1", port: .any)
        guard let nwListener = try? NWListener(using: params) else { return }
        nwListener.stateUpdateHandler = { [weak self] state in
            if case .ready = state, let actual = nwListener.port?.rawValue {
                self?.lock.lock()
                self?.port = actual
                self?.lock.unlock()
            }
        }
        nwListener.newConnectionHandler = { [weak self] conn in
            self?.handleConnection(conn)
        }
        listener = nwListener
        nwListener.start(queue: queue)
    }

    func stop() {
        listener?.cancel()
        listener = nil
        lock.lock()
        port = 0
        targets.removeAll()
        lock.unlock()
    }

    func registerStreamUrl(server: CompanionServerRecord, recordingId: String, partIndex: Int) -> String? {
        // Wait briefly if listener port is still binding.
        for _ in 0..<20 {
            lock.lock()
            let p = port
            lock.unlock()
            if p != 0 { break }
            Thread.sleep(forTimeInterval: 0.025)
        }
        lock.lock()
        let p = port
        guard p != 0 else {
            lock.unlock()
            return nil
        }
        let key = "\(token)/\(recordingId)/\(partIndex)"
        targets[key] = (server, recordingId, partIndex)
        lock.unlock()
        return "http://127.0.0.1:\(p)/\(key)/stream.ts"
    }

    private func handleConnection(_ conn: NWConnection) {
        conn.start(queue: queue)
        conn.receive(minimumIncompleteLength: 1, maximumLength: 16 * 1024) { [weak self] data, _, _, _ in
            guard let self, let data, let raw = String(data: data, encoding: .utf8) else {
                conn.cancel()
                return
            }
            let lines = raw.components(separatedBy: "\r\n")
            guard let requestLine = lines.first?.split(separator: " "), requestLine.count >= 2 else {
                conn.cancel()
                return
            }
            let reqPath = String(requestLine[1]).trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            let key = reqPath.replacingOccurrences(of: "/stream.ts", with: "")
            self.lock.lock()
            let entry = self.targets[key]
            self.lock.unlock()
            guard let entry else {
                conn.send(content: Data("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".utf8), completion: .contentProcessed { _ in
                    conn.cancel()
                })
                return
            }
            let rangeHeader = lines.first(where: { $0.lowercased().hasPrefix("range:") })?
                .split(separator: ":", maxSplits: 1)
                .last?
                .trimmingCharacters(in: .whitespaces)
            self.relayRemoteStream(conn: conn, server: entry.server, recordingId: entry.recordingId, partIndex: entry.partIndex, rangeHeader: rangeHeader)
        }
    }

    private func relayRemoteStream(
        conn: NWConnection,
        server: CompanionServerRecord,
        recordingId: String,
        partIndex: Int,
        rangeHeader: String?
    ) {
        guard let url = URL(string: "https://\(server.host):\(server.port)/api/dvr/recordings/\(recordingId)/stream?part=\(partIndex)") else {
            conn.cancel()
            return
        }
        let delegate = CompanionPinnedSessionDelegate(expectedFingerprintHex: server.serverFingerprint)
        let session = URLSession(configuration: .ephemeral, delegate: delegate, delegateQueue: nil)
        var req = URLRequest(url: url, timeoutInterval: 30)
        req.setValue("Bearer \(server.bearerToken)", forHTTPHeaderField: "Authorization")
        if let rangeHeader {
            req.setValue(rangeHeader, forHTTPHeaderField: "Range")
        }
        let task = session.dataTask(with: req) { data, resp, _ in
            defer { session.invalidateAndCancel() }
            guard let http = resp as? HTTPURLResponse, let data else {
                conn.send(content: Data("HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n".utf8), completion: .contentProcessed { _ in
                    conn.cancel()
                })
                return
            }
            var hdr = "HTTP/1.1 \(http.statusCode) OK\r\n"
            hdr += "Content-Type: video/mp2t\r\n"
            hdr += "Accept-Ranges: bytes\r\n"
            hdr += "Content-Length: \(data.count)\r\n"
            if let cr = http.value(forHTTPHeaderField: "Content-Range") {
                hdr += "Content-Range: \(cr)\r\n"
            }
            hdr += "Connection: close\r\n\r\n"
            var packet = Data(hdr.utf8)
            packet.append(data)
            conn.send(content: packet, completion: .contentProcessed { _ in
                conn.cancel()
            })
        }
        task.resume()
    }
}
