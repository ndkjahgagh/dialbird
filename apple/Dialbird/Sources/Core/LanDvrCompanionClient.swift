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
    var atomicScheduleTrims: Bool? = nil
}

struct CompanionWindowTrimPayload: Codable, Equatable {
    var recordingId: String
    var startMs: Int64
    var endMs: Int64
    var trimStart: Bool
    var trimEnd: Bool
    var prePaddingMinutes: Int
    var postPaddingMinutes: Int
}

struct CompanionRecordingItem: Codable, Identifiable, Equatable {
    var id: String
    var channelId: String
    var sourceId: String
    var channelTitle: String
    var groupKey: String?
    var feedKey: String?
    var title: String
    var startMs: Int64
    var endMs: Int64
    var prePaddingMinutes: Int?
    var postPaddingMinutes: Int?
    var status: String
    var detail: String
    var smbRelativePath: String? = nil
    var localBytes: Int64 = 0
    var streamReady: Bool = false
    var appliedTrims: [CompanionRecordingItem]? = nil

    enum CodingKeys: String, CodingKey {
        case id
        case channelId
        case sourceId
        case channelTitle
        case groupKey
        case feedKey
        case title
        case startMs
        case endMs
        case prePaddingMinutes
        case postPaddingMinutes
        case status
        case detail
        case smbRelativePath
        case localBytes
        case streamReady
        case appliedTrims
    }

    init(
        id: String,
        channelId: String,
        sourceId: String,
        channelTitle: String,
        groupKey: String? = nil,
        feedKey: String? = nil,
        title: String,
        startMs: Int64,
        endMs: Int64,
        prePaddingMinutes: Int? = nil,
        postPaddingMinutes: Int? = nil,
        status: String,
        detail: String,
        smbRelativePath: String? = nil,
        localBytes: Int64 = 0,
        streamReady: Bool = false,
        appliedTrims: [CompanionRecordingItem]? = nil
    ) {
        self.id = id
        self.channelId = channelId
        self.sourceId = sourceId
        self.channelTitle = channelTitle
        self.groupKey = groupKey
        self.feedKey = feedKey
        self.title = title
        self.startMs = startMs
        self.endMs = endMs
        self.prePaddingMinutes = prePaddingMinutes
        self.postPaddingMinutes = postPaddingMinutes
        self.status = status
        self.detail = detail
        self.smbRelativePath = smbRelativePath
        self.localBytes = localBytes
        self.streamReady = streamReady
        self.appliedTrims = appliedTrims
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        channelId = try c.decode(String.self, forKey: .channelId)
        sourceId = try c.decode(String.self, forKey: .sourceId)
        channelTitle = try c.decode(String.self, forKey: .channelTitle)
        groupKey = try c.decodeIfPresent(String.self, forKey: .groupKey)
        feedKey = try c.decodeIfPresent(String.self, forKey: .feedKey)
        title = try c.decode(String.self, forKey: .title)
        startMs = try c.decode(Int64.self, forKey: .startMs)
        endMs = try c.decode(Int64.self, forKey: .endMs)
        prePaddingMinutes = try c.decodeIfPresent(Int.self, forKey: .prePaddingMinutes)
        postPaddingMinutes = try c.decodeIfPresent(Int.self, forKey: .postPaddingMinutes)
        status = try c.decode(String.self, forKey: .status)
        detail = try c.decodeIfPresent(String.self, forKey: .detail) ?? ""
        smbRelativePath = try c.decodeIfPresent(String.self, forKey: .smbRelativePath)
        localBytes = try c.decodeIfPresent(Int64.self, forKey: .localBytes) ?? 0
        streamReady = try c.decodeIfPresent(Bool.self, forKey: .streamReady) ?? false
        appliedTrims = try c.decodeIfPresent([CompanionRecordingItem].self, forKey: .appliedTrims)
    }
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

private struct CompanionErrorReply: Decodable {
    var error: String?
}

struct CompanionSchedulePayload: Codable, Equatable {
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
    var applyPadding: Bool = false
    var trims: [CompanionWindowTrimPayload] = []
    var originDevice: String
}

/// Pinned-TLS + Bearer client for Dialbird's Windows Desktop LAN DVR Companion (`:dvr-agent`),
/// enabling iPhone, iPad, and Apple TV to schedule closed-app recordings onto a Windows PC / NAS.
final class LanDvrCompanionClient: NSObject {
    static let keychainKey = "dialbird.lan_companion_server_v1"
    static let bonjourServiceType = "_dialbird-dvr._tcp"
    private static let scheduleRequestDeadline: TimeInterval = 10

    private let keychain: AppleKeychainStore
    private let lock = NSLock()
    private var pairedServer: CompanionServerRecord?
    private var loopbackProxy: CompanionLoopbackStreamProxy?
    private var mutationRestrictedProvider: (() -> Bool)?
    private var onPairingChanged: (() -> Void)?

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

    /// Wires the store's `MainUiState.isMutationRestricted` (Kids lock or parental lock) so pairing
    /// changes fail closed while the active profile may not mutate settings.
    func setMutationRestrictedProvider(_ provider: @escaping () -> Bool) {
        lock.lock()
        mutationRestrictedProvider = provider
        lock.unlock()
    }

    func setOnPairingChanged(_ handler: @escaping () -> Void) {
        lock.lock()
        onPairingChanged = handler
        lock.unlock()
    }

    private func ensurePairingMutationAllowed() throws {
        lock.lock()
        let provider = mutationRestrictedProvider
        lock.unlock()
        if provider?() == true {
            throw NSError(domain: "LanCompanion", code: -13, userInfo: [NSLocalizedDescriptionKey: "Parent access is required."])
        }
    }

    func unpair() throws {
        try ensurePairingMutationAllowed()
        try keychain.deleteValue(forKey: Self.keychainKey)
        lock.lock()
        pairedServer = nil
        let proxy = loopbackProxy
        loopbackProxy = nil
        let notify = onPairingChanged
        lock.unlock()
        proxy?.stop()
        notify?()
    }

    func probe(host: String, port: Int = 44789) async throws -> String {
        guard let urlHost = Self.validatedLanHostForUrl(host), port > 0 && port <= 65535 else {
            throw NSError(domain: "LanCompanion", code: -1, userInfo: [NSLocalizedDescriptionKey: "Invalid Companion LAN host or port"])
        }
        guard let url = URL(string: "https://\(urlHost):\(port)/api/dvr/probe") else {
            throw NSError(domain: "LanCompanion", code: -2)
        }
        // Explicit TOFU probe: accept the TLS handshake solely to capture the observed leaf cert SHA-256.
        let delegate = CompanionPinnedSessionDelegate(expectedFingerprintHex: nil, allowTrustOnFirstUseProbe: true)
        let session = URLSession(configuration: .ephemeral, delegate: delegate, delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        var req = URLRequest(url: url, timeoutInterval: 6)
        req.httpMethod = "GET"
        let (_, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse, http.statusCode == 200 else {
            throw NSError(domain: "LanCompanion", code: -3, userInfo: [NSLocalizedDescriptionKey: "Probe failed"])
        }
        // Always return the cryptographically observed TLS peer certificate SHA-256, never the server's JSON claim.
        if let observed = delegate.observedFingerprintHex, !observed.isEmpty {
            return observed
        }
        throw NSError(domain: "LanCompanion", code: -4, userInfo: [NSLocalizedDescriptionKey: "Missing observed server TLS fingerprint"])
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
        try ensurePairingMutationAllowed()
        guard let urlHost = Self.validatedLanHostForUrl(host), port > 0 && port <= 65535 else {
            throw NSError(domain: "LanCompanion", code: -1, userInfo: [NSLocalizedDescriptionKey: "Invalid Companion LAN host or port"])
        }
        let cleanHost = Self.stripBrackets(host)
        let cleanPin = expectedFingerprint.filter { $0.isHexDigit }.uppercased()
        guard cleanPin.count >= 32 else {
            throw NSError(domain: "LanCompanion", code: -5, userInfo: [NSLocalizedDescriptionKey: "Expected server fingerprint must be at least 32 hex chars"])
        }
        guard let url = URL(string: "https://\(urlHost):\(port)/api/dvr/pair") else {
            throw NSError(domain: "LanCompanion", code: -2)
        }
        let delegate = CompanionPinnedSessionDelegate(expectedFingerprintHex: cleanPin, allowTrustOnFirstUseProbe: false)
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
        let pinnedFingerprint = delegate.observedFingerprintHex ?? cleanPin
        let record = CompanionServerRecord(
            host: cleanHost,
            port: port,
            friendlyName: friendlyName.isEmpty ? cleanHost : friendlyName,
            serverFingerprint: pinnedFingerprint,
            bearerToken: reply.bearerToken,
            clientId: reply.clientId
        )
        let raw = try JSONEncoder().encode(record)
        guard let str = String(data: raw, encoding: .utf8) else {
            throw AppleKeychainError.stringEncodingFailed
        }
        try ensurePairingMutationAllowed()
        try keychain.writeString(str, forKey: Self.keychainKey)
        lock.lock()
        pairedServer = record
        let notify = onPairingChanged
        lock.unlock()
        notify?()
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
        return try await fetchRecordings(server: server)
    }

    private func fetchRecordings(server: CompanionServerRecord, confirmSchedule: Bool = false) async throws -> [CompanionRecordingItem] {
        let path = confirmSchedule ? "/api/dvr/recordings?confirmSchedule=true" : "/api/dvr/recordings"
        let (data, response) = try await authorizedRequest(
            server: server, path: path, method: "GET",
            resourceTimeout: confirmSchedule ? Self.scheduleRequestDeadline : nil
        )
        if confirmSchedule, response.value(forHTTPHeaderField: "X-Dialbird-Schedule-Confirmed") != "true" {
            throw NSError(domain: "LanCompanion", code: -12)
        }
        return try JSONDecoder().decode([CompanionRecordingItem].self, from: data)
    }

    func scheduleRecording(
        item: Recording,
        applyPadding: Bool = false,
        trims: [CompanionWindowTrimPayload] = [],
        originDevice: String
    ) async throws -> CompanionRecordingItem {
        guard let server = currentServer else {
            throw NSError(domain: "LanCompanion", code: -10, userInfo: [
                NSLocalizedDescriptionKey: "DVR scheduling requires a paired LAN DVR Companion."
            ])
        }
        if !trims.isEmpty {
            let (data, _) = try await authorizedRequest(
                server: server, path: "/api/dvr/status", method: "GET", resourceTimeout: Self.scheduleRequestDeadline
            )
            let status = try JSONDecoder().decode(CompanionStatusResponse.self, from: data)
            guard status.atomicScheduleTrims == true else {
                throw NSError(domain: "LanCompanion", code: -11, userInfo: [
                    NSLocalizedDescriptionKey: "Update LAN DVR Companion to schedule recordings with overlapping padding."
                ])
            }
        }
        let payload = Self.makeSchedulePayload(
            item: item,
            applyPadding: applyPadding,
            trims: trims,
            originDevice: originDevice
        )
        let body = try JSONEncoder().encode(payload)
        return try await Self.confirmSchedule(
            payload: payload,
            submit: {
                let (data, _) = try await self.authorizedRequest(
                    server: server, path: "/api/dvr/recordings/schedule", method: "POST", body: body,
                    resourceTimeout: Self.scheduleRequestDeadline
                )
                return try JSONDecoder().decode(CompanionRecordingItem.self, from: data)
            },
            readBack: { try await self.fetchRecordings(server: server, confirmSchedule: true) }
        )
    }

    static func confirmSchedule(
        payload: CompanionSchedulePayload,
        submit: () async throws -> CompanionRecordingItem,
        readBack: () async throws -> [CompanionRecordingItem]
    ) async throws -> CompanionRecordingItem {
        var serverError: Error?
        do {
            let receipt = try await submit()
            if let confirmed = confirmedSchedule(receipt, trims: payload.trims, from: receipt.appliedTrims ?? []) {
                return confirmed
            }
        } catch {
            let response = error as NSError
            if response.domain == "LanCompanion", (400..<500).contains(response.code), response.code != 408 {
                throw error
            }
            if response.domain == "LanCompanion", (500..<600).contains(response.code) {
                serverError = error
            }
        }

        // A lost reply can follow a successful remote commit. Re-read the original server and
        // require both the requested recording and each trim. Never issue a second mutation here.
        if let rows = try? await readBack() {
            if let main = rows.first(where: {
                $0.id == payload.id && $0.startMs == payload.startMs && $0.endMs == payload.endMs
            }), let confirmed = confirmedSchedule(main, trims: payload.trims, from: rows) {
                return confirmed
            }
            if let serverError { throw serverError }
        }
        throw NSError(domain: "LanCompanion", code: -12, userInfo: [
            NSLocalizedDescriptionKey: "LAN DVR Companion could not confirm the schedule. Check its recordings before retrying."
        ])
    }

    private static func confirmedSchedule(
        _ main: CompanionRecordingItem,
        trims: [CompanionWindowTrimPayload],
        from rows: [CompanionRecordingItem]
    ) -> CompanionRecordingItem? {
        let acceptedStatuses = [
            Recording.Companion.shared.SCHEDULED, Recording.Companion.shared.ACTIVE,
            Recording.Companion.shared.COMPLETE, Recording.Companion.shared.PARTIAL,
        ]
        guard acceptedStatuses.contains(main.status), main.endMs > main.startMs else { return nil }
        let byId = Dictionary(rows.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        var confirmed = main
        var applied: [CompanionRecordingItem] = []
        for trim in trims {
            guard let row = byId[trim.recordingId],
                  row.id != main.id, row.endMs > row.startMs, acceptedStatuses.contains(row.status),
                  !trim.trimStart || (row.startMs >= trim.startMs && (row.prePaddingMinutes ?? Int.max) <= trim.prePaddingMinutes),
                  !trim.trimEnd || (row.endMs <= trim.endMs && (row.postPaddingMinutes ?? Int.max) <= trim.postPaddingMinutes) else {
                return nil
            }
            applied.append(row)
        }
        confirmed.appliedTrims = applied
        return confirmed
    }

    static func makeSchedulePayload(
        item: Recording,
        applyPadding: Bool = false,
        trims: [CompanionWindowTrimPayload] = [],
        originDevice: String
    ) -> CompanionSchedulePayload {
        CompanionSchedulePayload(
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
            applyPadding: applyPadding,
            trims: trims,
            originDevice: originDevice
        )
    }

    func cancelRecording(id: String) async throws {
        guard let server = currentServer, let encId = Self.encodedPathId(id) else { return }
        _ = try await authorizedRequest(server: server, path: "/api/dvr/recordings/\(encId)/cancel", method: "POST")
    }

    func deleteRecording(id: String) async throws {
        guard let server = currentServer, let encId = Self.encodedPathId(id) else { return }
        _ = try await authorizedRequest(server: server, path: "/api/dvr/recordings/\(encId)", method: "DELETE")
    }

    func revokeLoopbackStreams() {
        lock.lock()
        let proxy = loopbackProxy
        loopbackProxy = nil
        lock.unlock()
        proxy?.stop()
    }

    /// Starts or returns a localhost loopback proxy URL that authenticates with the Windows PC
    /// using the pinned TLS certificate + Bearer token so AVPlayer/MPVKit can stream seamlessly.
    func playbackLoopbackUrl(recordingId: String, partIndex: Int = 0) -> String? {
        guard let safeId = Self.encodedPathId(recordingId) else { return nil }
        lock.lock()
        guard let server = pairedServer else {
            lock.unlock()
            return nil
        }
        let proxy: CompanionLoopbackStreamProxy
        if let existing = loopbackProxy {
            proxy = existing
        } else {
            let created = CompanionLoopbackStreamProxy()
            created.start()
            loopbackProxy = created
            proxy = created
        }
        lock.unlock()

        guard let url = proxy.registerStreamUrl(server: server, recordingId: safeId, partIndex: partIndex) else {
            return nil
        }
        lock.lock()
        let stillActive = (loopbackProxy === proxy && pairedServer != nil)
        lock.unlock()
        return stillActive ? url : nil
    }

    /// Discovers Windows LAN DVR Companion instances advertised on Bonjour (`_dialbird-dvr._tcp.`).
    func discoverCompanionServers(timeoutSec: TimeInterval = 2.5) async -> [DiscoveredCompanionServer] {
        let cancelBox = DiscoveryCancellationBox()
        return await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                let browser = BonjourServiceDiscovery(serviceType: Self.bonjourServiceType, timeoutSec: timeoutSec) { found in
                    continuation.resume(returning: found)
                }
                if cancelBox.attachAndCheckCancelled(browser) {
                    browser.cancel()
                    return
                }
                browser.start()
            }
        } onCancel: {
            cancelBox.cancel()
        }
    }

    private func authorizedRequest(
        server: CompanionServerRecord,
        path: String,
        method: String,
        body: Data? = nil,
        resourceTimeout: TimeInterval? = nil
    ) async throws -> (Data, HTTPURLResponse) {
        guard let urlHost = Self.validatedLanHostForUrl(server.host),
              let url = URL(string: "https://\(urlHost):\(server.port)\(path)") else {
            throw NSError(domain: "LanCompanion", code: -2)
        }
        let delegate = CompanionPinnedSessionDelegate(
            expectedFingerprintHex: server.serverFingerprint,
            allowTrustOnFirstUseProbe: false
        )
        let configuration = URLSessionConfiguration.ephemeral
        if let resourceTimeout { configuration.timeoutIntervalForResource = resourceTimeout }
        let session = URLSession(configuration: configuration, delegate: delegate, delegateQueue: nil)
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
            let decodedErr = try? JSONDecoder().decode(CompanionErrorReply.self, from: data)
            let msg = decodedErr?.error?.trimmingCharacters(in: .whitespacesAndNewlines)
            let reason = (msg?.isEmpty == false) ? msg! : "Companion HTTP \(http.statusCode)"
            throw NSError(domain: "LanCompanion", code: http.statusCode, userInfo: [NSLocalizedDescriptionKey: reason])
        }
        return (data, http)
    }

    static func encodedPathId(_ raw: String) -> String? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !trimmed.contains(".."), !trimmed.contains("/"), !trimmed.contains("\\") else {
            return nil
        }
        let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "-_."))
        return trimmed.addingPercentEncoding(withAllowedCharacters: allowed)
    }

    static func stripBrackets(_ host: String) -> String {
        var h = host.trimmingCharacters(in: .whitespacesAndNewlines)
        if h.hasPrefix("[") && h.hasSuffix("]") && h.count >= 2 {
            h = String(h.dropFirst().dropLast())
        }
        return h
    }

    static func validatedLanHostForUrl(_ rawHost: String) -> String? {
        let clean = stripBrackets(rawHost)
        guard !clean.isEmpty,
              !clean.contains("/"),
              !clean.contains("\\"),
              !clean.contains("?"),
              !clean.contains("#"),
              !clean.contains("@"),
              !clean.contains(" ") else {
            return nil
        }
        // Reject raw public internet IPv4 literals; allow RFC1918/link-local/loopback/ULA/mDNS/hostnames.
        if isIpv4Literal(clean) && !isPrivateOrLocalIpv4(clean) {
            return nil
        }
        if clean.contains(":") {
            guard isPrivateOrLocalIpv6(clean) else { return nil }
            return "[\(clean)]"
        }
        return clean
    }

    private static func isIpv4Literal(_ s: String) -> Bool {
        var addr = in_addr()
        return inet_pton(AF_INET, s, &addr) == 1
    }

    private static func isPrivateOrLocalIpv4(_ s: String) -> Bool {
        let parts = s.split(separator: ".").compactMap { Int($0) }
        guard parts.count == 4 else { return false }
        let a = parts[0], b = parts[1]
        if a == 10 { return true }
        if a == 172 && (16...31).contains(b) { return true }
        if a == 192 && b == 168 { return true }
        if a == 169 && b == 254 { return true }
        if a == 127 { return true }
        return false
    }

    private static func isPrivateOrLocalIpv6(_ s: String) -> Bool {
        let bare = s.split(separator: "%").first.map(String.init) ?? s
        var addr = in6_addr()
        guard inet_pton(AF_INET6, bare, &addr) == 1 else { return false }
        let bytes = withUnsafeBytes(of: addr) { Array($0) }
        guard bytes.count == 16 else { return false }
        // Loopback ::1
        if bytes[0..<15].allSatisfy({ $0 == 0 }) && bytes[15] == 1 { return true }
        // Link-local fe80::/10
        if bytes[0] == 0xfe && (bytes[1] & 0xc0) == 0x80 { return true }
        // Unique local fc00::/7
        if (bytes[0] & 0xfe) == 0xfc { return true }
        return false
    }
}

/// Fail-closed certificate-fingerprint-pinning `URLSessionDelegate`.
/// Requires a valid >= 32 hex char SHA-256 fingerprint on all authenticated calls;
/// only allows unpinned certificate capture when `allowTrustOnFirstUseProbe == true`.
final class CompanionPinnedSessionDelegate: NSObject, URLSessionDelegate {
    private let expectedNormalizedHex: String?
    private let allowTrustOnFirstUseProbe: Bool
    private let lock = NSLock()
    private(set) var observedFingerprintHex: String?

    init(expectedFingerprintHex: String?, allowTrustOnFirstUseProbe: Bool = false) {
        if let expectedFingerprintHex {
            let norm = expectedFingerprintHex.filter { $0.isHexDigit }.uppercased()
            self.expectedNormalizedHex = norm.isEmpty ? nil : norm
        } else {
            self.expectedNormalizedHex = nil
        }
        self.allowTrustOnFirstUseProbe = allowTrustOnFirstUseProbe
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

        if evaluateCertificateFingerprintDecision(observedSha256Hex: hex) {
            completionHandler(.useCredential, URLCredential(trust: trust))
        } else {
            completionHandler(.cancelAuthenticationChallenge, nil)
        }
    }

    func evaluateCertificateFingerprintDecision(observedSha256Hex: String) -> Bool {
        let hex = observedSha256Hex.filter { $0.isHexDigit }.uppercased()
        guard hex.count >= 32 else { return false }
        if let expected = expectedNormalizedHex {
            guard expected.count >= 32, hex.hasPrefix(expected) || expected.hasPrefix(hex) else {
                return false
            }
            return true
        }
        // Fail closed unless caller explicitly opted into unauthenticated TOFU certificate probing.
        return allowTrustOnFirstUseProbe
    }
}

private final class DiscoveryCancellationBox {
    private let lock = NSLock()
    private var cancelled = false
    private var browser: BonjourServiceDiscovery?

    func attachAndCheckCancelled(_ discovery: BonjourServiceDiscovery) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        browser = discovery
        return cancelled
    }

    func cancel() {
        lock.lock()
        cancelled = true
        let active = browser
        lock.unlock()
        active?.cancel()
    }
}

private final class BonjourServiceDiscovery {
    private enum State {
        case idle
        case running
        case finished
    }

    private let serviceType: String
    private let timeoutSec: TimeInterval
    private let completion: ([DiscoveredCompanionServer]) -> Void
    private let queue = DispatchQueue(label: "com.dialbird.bonjour.browser")
    private var browser: NWBrowser?
    private var activeResolutions: [NWConnection] = []
    private var discovered: [DiscoveredCompanionServer] = []
    private var state: State = .idle
    private var timeoutWorkItem: DispatchWorkItem?
    private var selfRetain: BonjourServiceDiscovery?
    private let lock = NSLock()

    init(serviceType: String, timeoutSec: TimeInterval, completion: @escaping ([DiscoveredCompanionServer]) -> Void) {
        self.serviceType = serviceType
        self.timeoutSec = timeoutSec
        self.completion = completion
    }

    func start() {
        lock.lock()
        guard state == .idle else {
            lock.unlock()
            return
        }
        state = .running
        selfRetain = self
        lock.unlock()

        let params = NWParameters.tcp
        params.includePeerToPeer = true
        let descriptor = NWBrowser.Descriptor.bonjour(type: serviceType, domain: "local.")
        let nwBrowser = NWBrowser(for: descriptor, using: params)

        lock.lock()
        guard state == .running else {
            lock.unlock()
            return
        }
        self.browser = nwBrowser
        let timeoutItem = DispatchWorkItem { [weak self] in
            self?.finish()
        }
        self.timeoutWorkItem = timeoutItem
        lock.unlock()

        nwBrowser.browseResultsChangedHandler = { [weak self] results, _ in
            self?.handleResults(results)
        }
        nwBrowser.stateUpdateHandler = { [weak self] browserState in
            if case .failed = browserState {
                self?.finish()
            }
        }
        nwBrowser.start(queue: queue)
        queue.asyncAfter(deadline: .now() + timeoutSec, execute: timeoutItem)
    }

    func cancel() {
        finish()
    }

    private func handleResults(_ results: Set<NWBrowser.Result>) {
        for result in results {
            guard case let .service(name: svcName, type: _, domain: _, interface: _) = result.endpoint else {
                continue
            }
            let conn = NWConnection(to: result.endpoint, using: .tcp)
            lock.lock()
            if state == .finished {
                lock.unlock()
                return
            }
            activeResolutions.append(conn)
            lock.unlock()

            conn.stateUpdateHandler = { [weak self, weak conn] connState in
                guard let self, let conn else { return }
                switch connState {
                case .ready:
                    if case let .hostPort(host: nwHost, port: nwPort) = conn.currentPath?.remoteEndpoint {
                        let rawHost: String
                        switch nwHost {
                        case .ipv4(let v4): rawHost = "\(v4)"
                        case .ipv6(let v6): rawHost = "\(v6)"
                        case .name(let n, _): rawHost = n
                        @unknown default: rawHost = "\(nwHost)"
                        }
                        let cleanHost = rawHost.split(separator: "%").first.map(String.init) ?? rawHost
                        let portNum = Int(nwPort.rawValue)
                        if !cleanHost.isEmpty, portNum > 0 {
                            self.lock.lock()
                            if self.state == .running,
                               !self.discovered.contains(where: { $0.host == cleanHost && $0.port == portNum }) {
                                self.discovered.append(
                                    DiscoveredCompanionServer(name: svcName, host: cleanHost, port: portNum)
                                )
                            }
                            self.lock.unlock()
                        }
                    }
                    conn.cancel()
                case .failed, .cancelled:
                    break
                default:
                    break
                }
            }
            conn.start(queue: queue)
        }
    }

    private func finish() {
        lock.lock()
        if state == .finished {
            lock.unlock()
            return
        }
        state = .finished
        let snapshot = discovered
        let toCancel = activeResolutions
        activeResolutions.removeAll()
        let activeBrowser = browser
        browser = nil
        let workItem = timeoutWorkItem
        timeoutWorkItem = nil
        lock.unlock()

        workItem?.cancel()
        activeBrowser?.cancel()
        toCancel.forEach { $0.cancel() }
        completion(snapshot)

        lock.lock()
        selfRetain = nil
        lock.unlock()
    }
}

/// Loopback-only HTTP relay on 127.0.0.1 translating unauthenticated local player HEAD/Range requests
/// into certificate-fingerprint-pinned + Bearer-authenticated incremental HTTPS streams to the Windows PC.
private final class CompanionLoopbackStreamProxy {
    private var listener: NWListener?
    private let queue = DispatchQueue(label: "com.dialbird.companion.proxy")
    private var port: UInt16 = 0
    private var isStopped = false
    private let token = UUID().uuidString.replacingOccurrences(of: "-", with: "")
    private var targets: [String: (server: CompanionServerRecord, recordingId: String, partIndex: Int)] = [:]
    private var activeConnections: [ObjectIdentifier: NWConnection] = [:]
    private var activeRelays: [ObjectIdentifier: CompanionStreamingRelayDelegate] = [:]
    private let lock = NSLock()

    func start() {
        lock.lock()
        guard !isStopped, listener == nil else {
            lock.unlock()
            return
        }
        let params = NWParameters.tcp
        params.requiredLocalEndpoint = NWEndpoint.hostPort(host: "127.0.0.1", port: .any)
        guard let nwListener = try? NWListener(using: params) else {
            lock.unlock()
            return
        }
        listener = nwListener
        lock.unlock()

        nwListener.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            if case .ready = state, let actual = nwListener.port?.rawValue {
                self.lock.lock()
                let stopped = self.isStopped
                if !stopped {
                    self.port = actual
                }
                self.lock.unlock()
                if stopped {
                    nwListener.cancel()
                }
            }
        }
        nwListener.newConnectionHandler = { [weak self] conn in
            self?.handleConnection(conn)
        }
        nwListener.start(queue: queue)
    }

    func stop() {
        lock.lock()
        isStopped = true
        let activeListener = listener
        listener = nil
        port = 0
        targets.removeAll()
        let relays = Array(activeRelays.values)
        activeRelays.removeAll()
        let conns = Array(activeConnections.values)
        activeConnections.removeAll()
        lock.unlock()

        activeListener?.cancel()
        relays.forEach { $0.cancelRelay() }
        conns.forEach { $0.cancel() }
    }

    func registerStreamUrl(server: CompanionServerRecord, recordingId: String, partIndex: Int) -> String? {
        for _ in 0..<20 {
            lock.lock()
            let p = port
            let stopped = isStopped
            lock.unlock()
            if stopped || p != 0 { break }
            Thread.sleep(forTimeInterval: 0.025)
        }
        lock.lock()
        let p = port
        guard !isStopped, p != 0 else {
            lock.unlock()
            return nil
        }
        let key = "\(token)/\(recordingId)/\(partIndex)"
        targets[key] = (server, recordingId, partIndex)
        lock.unlock()
        return "http://127.0.0.1:\(p)/\(key)/stream.ts"
    }

    private func removeTrackedConnection(_ connId: ObjectIdentifier) {
        lock.lock()
        activeConnections.removeValue(forKey: connId)
        let relay = activeRelays.removeValue(forKey: connId)
        lock.unlock()
        relay?.cancelRelay()
    }

    private func handleConnection(_ conn: NWConnection) {
        let connId = ObjectIdentifier(conn)
        lock.lock()
        if isStopped {
            lock.unlock()
            conn.cancel()
            return
        }
        activeConnections[connId] = conn
        lock.unlock()

        conn.stateUpdateHandler = { [weak self] state in
            switch state {
            case .cancelled, .failed:
                self?.removeTrackedConnection(connId)
            default:
                break
            }
        }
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
            let method = String(requestLine[0]).uppercased()
            let reqPath = String(requestLine[1]).trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            let key = reqPath.replacingOccurrences(of: "/stream.ts", with: "")
            self.lock.lock()
            let stopped = self.isStopped
            let entry = stopped ? nil : self.targets[key]
            self.lock.unlock()
            guard let entry, (method == "GET" || method == "HEAD") else {
                let status = entry == nil ? "404 Not Found" : "405 Method Not Allowed"
                conn.send(content: Data("HTTP/1.1 \(status)\r\nConnection: close\r\n\r\n".utf8), completion: .contentProcessed { _ in
                    conn.cancel()
                })
                return
            }
            let rangeHeader = lines.first(where: { $0.lowercased().hasPrefix("range:") })?
                .split(separator: ":", maxSplits: 1)
                .last?
                .trimmingCharacters(in: .whitespaces)
            self.relayRemoteStream(
                conn: conn,
                connId: connId,
                method: method,
                server: entry.server,
                recordingId: entry.recordingId,
                partIndex: entry.partIndex,
                rangeHeader: rangeHeader
            )
        }
    }

    private func relayRemoteStream(
        conn: NWConnection,
        connId: ObjectIdentifier,
        method: String,
        server: CompanionServerRecord,
        recordingId: String,
        partIndex: Int,
        rangeHeader: String?
    ) {
        guard let urlHost = LanDvrCompanionClient.validatedLanHostForUrl(server.host),
              let url = URL(string: "https://\(urlHost):\(server.port)/api/dvr/recordings/\(recordingId)/stream?part=\(partIndex)") else {
            conn.cancel()
            return
        }
        var req = URLRequest(url: url, timeoutInterval: 30)
        req.httpMethod = method
        req.setValue("Bearer \(server.bearerToken)", forHTTPHeaderField: "Authorization")
        if let rangeHeader {
            req.setValue(rangeHeader, forHTTPHeaderField: "Range")
        }
        let relay = CompanionStreamingRelayDelegate(
            conn: conn,
            expectedFingerprintHex: server.serverFingerprint
        )
        lock.lock()
        if isStopped {
            lock.unlock()
            relay.cancelRelay()
            return
        }
        activeRelays[connId] = relay
        lock.unlock()

        let session = URLSession(configuration: .ephemeral, delegate: relay, delegateQueue: nil)
        let task = session.dataTask(with: req)
        relay.attach(session: session, task: task)
        task.resume()
    }
}

private final class CompanionStreamingRelayDelegate: NSObject, URLSessionDataDelegate {
    private let conn: NWConnection
    private let pinDelegate: CompanionPinnedSessionDelegate
    private let stateLock = NSLock()
    private weak var session: URLSession?
    private weak var task: URLSessionDataTask?
    private let sendQueue = DispatchQueue(label: "com.dialbird.companion.relay.send")
    private var headersSent = false
    private let sendBudget = AppleProxySendBudget()
    private var isCancelled = false

    init(conn: NWConnection, expectedFingerprintHex: String) {
        self.conn = conn
        self.pinDelegate = CompanionPinnedSessionDelegate(
            expectedFingerprintHex: expectedFingerprintHex,
            allowTrustOnFirstUseProbe: false
        )
        super.init()
    }

    func attach(session: URLSession, task: URLSessionDataTask) {
        stateLock.lock()
        self.session = session
        self.task = task
        let cancelled = isCancelled
        stateLock.unlock()
        if cancelled {
            task.cancel()
            session.invalidateAndCancel()
        }
    }

    func cancelRelay() {
        stateLock.lock()
        if isCancelled {
            stateLock.unlock()
            return
        }
        isCancelled = true
        let activeTask = task
        let activeSession = session
        stateLock.unlock()

        sendBudget.stop()
        activeTask?.cancel()
        activeSession?.invalidateAndCancel()
        conn.cancel()
    }

    func urlSession(
        _ session: URLSession,
        didReceive challenge: URLAuthenticationChallenge,
        completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
    ) {
        pinDelegate.urlSession(session, didReceive: challenge, completionHandler: completionHandler)
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        guard let http = response as? HTTPURLResponse else {
            completionHandler(.cancel)
            return
        }
        let reason = HTTPURLResponse.localizedString(forStatusCode: http.statusCode)
        var hdr = "HTTP/1.1 \(http.statusCode) \(reason)\r\n"
        hdr += "Content-Type: \(http.value(forHTTPHeaderField: "Content-Type") ?? "video/mp2t")\r\n"
        hdr += "Accept-Ranges: bytes\r\n"
        if http.expectedContentLength >= 0 {
            hdr += "Content-Length: \(http.expectedContentLength)\r\n"
        }
        if let cr = http.value(forHTTPHeaderField: "Content-Range") {
            hdr += "Content-Range: \(cr)\r\n"
        }
        hdr += "Connection: close\r\n\r\n"
        stateLock.lock()
        headersSent = true
        let cancelled = isCancelled
        stateLock.unlock()
        if cancelled {
            completionHandler(.cancel)
            return
        }
        sendQueue.async { [conn = self.conn] in
            conn.send(content: Data(hdr.utf8), completion: .contentProcessed { _ in })
        }
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard !data.isEmpty else { return }
        guard sendBudget.admit(data.count, suspend: { dataTask.suspend() }) else {
            cancelRelay()
            return
        }

        let chunkSize = data.count
        sendQueue.async { [weak self, conn = self.conn] in
            conn.send(content: data, completion: .contentProcessed { err in
                guard let self else { return }
                if err != nil {
                    self.cancelRelay()
                    return
                }
                self.sendBudget.complete(chunkSize, resume: { dataTask.resume() })
            })
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        stateLock.lock()
        let sentHeaders = headersSent
        let cancelled = isCancelled
        stateLock.unlock()
        guard !cancelled else {
            session.finishTasksAndInvalidate()
            return
        }
        sendQueue.async { [conn = self.conn] in
            if error != nil && !sentHeaders {
                conn.send(content: Data("HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n".utf8), completion: .contentProcessed { _ in
                    conn.cancel()
                })
            } else {
                conn.send(content: nil, contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { _ in
                    conn.cancel()
                })
            }
        }
        session.finishTasksAndInvalidate()
    }
}
