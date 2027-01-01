import Foundation
import CryptoKit
import Network
import Security
import DialbirdCore

struct CompanionServerRecord: Codable, Equatable, Identifiable, Sendable {
    var id: String { "\(host):\(port)" }
    var host: String
    var port: Int
    var friendlyName: String
    var serverFingerprint: String
    var bearerToken: String
    var clientId: String
}

struct CompanionStatusResponse: Codable, Sendable {
    var ok: Bool
    var packaged: Bool = false
    var activeCount: Int = 0
    var scheduledCount: Int = 0
    var serverFingerprint: String = ""
    var atomicScheduleTrims: Bool? = nil
}

struct CompanionWindowTrimPayload: Codable, Equatable, Sendable {
    var recordingId: String
    var startMs: Int64
    var endMs: Int64
    var trimStart: Bool
    var trimEnd: Bool
    var prePaddingMinutes: Int
    var postPaddingMinutes: Int
}

/// D04: Structured companion segment entry returned by newer LAN DVR Companion servers.
/// Matches `CompanionSegmentDto` (`segmentId`, `partIndex`, `storage`, `availability`, `fileName`, `sizeBytes`)
/// while remaining resilient to legacy `{index, kind, available, bytes}` payloads.
struct CompanionSegmentItem: Codable, Equatable, Sendable {
    var segmentId: String
    var partIndex: Int
    var storage: String
    var availability: String
    var fileName: String = ""
    var sizeBytes: Int64 = 0

    enum Availability: String, Equatable, Sendable {
        case present
        case unreachable
        case absent
    }

    var parsedAvailability: Availability {
        let norm = availability.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        switch norm {
        case "PRESENT", "AVAILABLE":
            return .present
        case "ABSENT", "MISSING", "DELETED", "NOT_FOUND":
            return .absent
        default:
            return .unreachable
        }
    }

    var isAvailable: Bool {
        parsedAvailability == .present
    }

    enum CodingKeys: String, CodingKey {
        case segmentId
        case partIndex
        case storage
        case availability
        case fileName
        case sizeBytes
        // Legacy fallback keys
        case index
        case kind
        case available
        case bytes
    }

    init(
        segmentId: String,
        partIndex: Int,
        storage: String,
        availability: String,
        fileName: String = "",
        sizeBytes: Int64 = 0
    ) {
        self.segmentId = segmentId
        self.partIndex = partIndex
        self.storage = storage
        self.availability = availability
        self.fileName = fileName
        self.sizeBytes = sizeBytes
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        let idx = try c.decodeIfPresent(Int.self, forKey: .partIndex)
            ?? c.decodeIfPresent(Int.self, forKey: .index)
            ?? 0
        partIndex = idx
        let stor = try c.decodeIfPresent(String.self, forKey: .storage)
            ?? c.decodeIfPresent(String.self, forKey: .kind)
            ?? "LOCAL"
        storage = stor
        segmentId = try c.decodeIfPresent(String.self, forKey: .segmentId) ?? "seg_\(stor.lowercased())_\(idx)"
        if let avail = try c.decodeIfPresent(String.self, forKey: .availability) {
            availability = avail
        } else if let boolAvail = try c.decodeIfPresent(Bool.self, forKey: .available) {
            availability = boolAvail ? "PRESENT" : "UNREACHABLE"
        } else {
            availability = "PRESENT"
        }
        fileName = try c.decodeIfPresent(String.self, forKey: .fileName) ?? ""
        sizeBytes = try c.decodeIfPresent(Int64.self, forKey: .sizeBytes)
            ?? c.decodeIfPresent(Int64.self, forKey: .bytes)
            ?? 0
    }

    func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(segmentId, forKey: .segmentId)
        try c.encode(partIndex, forKey: .partIndex)
        try c.encode(storage, forKey: .storage)
        try c.encode(availability, forKey: .availability)
        try c.encode(fileName, forKey: .fileName)
        try c.encode(sizeBytes, forKey: .sizeBytes)
    }
}

/// D04: Explicit probe outcome distinguishing HTTP 404/410 (confirmed absent), HTTP 409 (manifest/share conflict),
/// and HTTP 502/503 or transport errors (transient outage).
enum CompanionPartProbeResult: Equatable, Sendable {
    case available
    case notFound
    case conflict(httpStatus: Int)
    case transientUnavailable(httpStatus: Int?)
}

/// D04: Immutable per-part Companion stream binding preserving segment identity, manifest revision,
/// and storage availability without ever re-indexing later parts into slot 0.
struct ResolvedCompanionPlaybackPart: Equatable, Sendable {
    let partIndex: Int
    let segmentId: String?
    let manifestRevision: String?
    let availability: CompanionSegmentItem.Availability
    let streamUrl: String?
}

struct CompanionRecordingItem: Codable, Identifiable, Equatable, Sendable {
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
    /// D-45: `RecordingDetailCodes` value; the UI localizes it when `detail` is empty (nil from older companions).
    var detailCode: String? = nil
    /// H14 / M10: multi-part & commercial-skip metadata (nil/default from older companions).
    var failoverCount: Int? = nil
    var partCount: Int? = nil
    var adMarkersJson: String? = nil
    /// Guide rating of the recorded window (nil from older companions).
    var contentRating: String? = nil
    /// D04: Authoritative segment list and manifest revision from Companion (nil from older companions).
    var segments: [CompanionSegmentItem]? = nil
    var manifestRevision: String? = nil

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
        case detailCode
        case failoverCount
        case partCount
        case adMarkersJson
        case contentRating
        case segments
        case manifestRevision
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
        appliedTrims: [CompanionRecordingItem]? = nil,
        detailCode: String? = nil,
        failoverCount: Int? = nil,
        partCount: Int? = nil,
        adMarkersJson: String? = nil,
        contentRating: String? = nil,
        segments: [CompanionSegmentItem]? = nil,
        manifestRevision: String? = nil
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
        self.detailCode = detailCode
        self.failoverCount = failoverCount
        self.partCount = partCount
        self.adMarkersJson = adMarkersJson
        self.contentRating = contentRating
        self.segments = segments
        self.manifestRevision = manifestRevision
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
        detailCode = try c.decodeIfPresent(String.self, forKey: .detailCode)
        failoverCount = try c.decodeIfPresent(Int.self, forKey: .failoverCount)
        partCount = try c.decodeIfPresent(Int.self, forKey: .partCount)
        adMarkersJson = try c.decodeIfPresent(String.self, forKey: .adMarkersJson)
        contentRating = try c.decodeIfPresent(String.self, forKey: .contentRating)
        segments = try c.decodeIfPresent([CompanionSegmentItem].self, forKey: .segments)
        if let strRev = try? c.decodeIfPresent(String.self, forKey: .manifestRevision) {
            manifestRevision = strRev
        } else if let intRev = try? c.decodeIfPresent(Int64.self, forKey: .manifestRevision) {
            manifestRevision = String(intRev)
        } else {
            manifestRevision = nil
        }
    }
}

struct DiscoveredCompanionServer: Identifiable, Equatable, Sendable {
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
    /// D-45: machine-readable reason (a `DvrScheduleErrorReason` name) the app localizes instead of `error`.
    var code: String?
}

struct CompanionSchedulePayload: Codable, Equatable, Sendable {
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
    var contentRating: String = ""
}

/// Pinned-TLS + Bearer client for Dialbird's Windows Desktop LAN DVR Companion (`:dvr-agent`),
/// enabling iPhone, iPad, and Apple TV to schedule closed-app recordings onto a Windows PC / NAS.
final class LanDvrCompanionClient: NSObject, @unchecked Sendable {
    static let shared = LanDvrCompanionClient(keychain: AppleKeychainStore())
    private static let instancesLock = NSLock()
    private static let activeInstances = NSHashTable<LanDvrCompanionClient>.weakObjects()
    static let keychainKey = "dialbird.lan_companion_server_v1"
    static let bonjourServiceType = "_dialbird-dvr._tcp"
    /// `NSError.userInfo` key carrying the companion's machine-readable error `code`, when it sent one.
    static let errorCodeUserInfoKey = "LanCompanionErrorCode"
    private static let scheduleRequestDeadline: TimeInterval = 10
    private static let maxCachedApiSessions = 8

    private struct ApiSessionKey: Hashable {
        let host: String
        let port: Int
        let pinHex: String
        let resourceTimeoutMs: Int?
    }

    private let keychain: AppleKeychainStore
    private let lock = NSLock()
    private var pairedServer: CompanionServerRecord?
    private var loopbackProxy: CompanionLoopbackStreamProxy?
    // A borrower holds this object through data(for:), including the gap before task creation.
    private final class ApiSessionLease: @unchecked Sendable {
        let session: URLSession
        init(_ session: URLSession) { self.session = session }
        deinit { session.finishTasksAndInvalidate() }
    }

    private var apiSessions: [ApiSessionKey: ApiSessionLease] = [:]
    private var mutationRestrictedProvider: (() -> Bool)?
    private var onPairingChanged: (() -> Void)?

    deinit {
        invalidateApiSessions()
    }

    private func invalidateApiSessions() {
        lock.lock()
        let sessions = Array(apiSessions.values)
        apiSessions.removeAll()
        lock.unlock()
        withExtendedLifetime(sessions) {}
    }

    private func pooledApiSession(for server: CompanionServerRecord, resourceTimeout: TimeInterval?) -> ApiSessionLease {
        let key = ApiSessionKey(
            host: server.host.lowercased(),
            port: server.port,
            pinHex: server.serverFingerprint.lowercased(),
            resourceTimeoutMs: resourceTimeout.map { Int(($0 * 1000.0).rounded()) }
        )
        lock.lock()
        if let existing = apiSessions[key] {
            lock.unlock()
            return existing
        }
        var evicted: ApiSessionLease?
        if apiSessions.count >= Self.maxCachedApiSessions, let firstKey = apiSessions.keys.first {
            evicted = apiSessions.removeValue(forKey: firstKey)
        }
        let delegate = CompanionPinnedSessionDelegate(
            expectedFingerprintHex: server.serverFingerprint,
            allowTrustOnFirstUseProbe: false
        )
        let configuration = URLSessionConfiguration.ephemeral
        configuration.httpCookieStorage = nil
        configuration.httpShouldSetCookies = false
        configuration.urlCache = nil
        configuration.urlCredentialStorage = nil
        configuration.httpAdditionalHeaders = nil
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        if let resourceTimeout { configuration.timeoutIntervalForResource = resourceTimeout }
        let created = ApiSessionLease(URLSession(configuration: configuration, delegate: delegate, delegateQueue: nil))
        apiSessions[key] = created
        lock.unlock()
        withExtendedLifetime(evicted) {}
        return created
    }

    init(keychain: AppleKeychainStore) {
        self.keychain = keychain
        super.init()
        Self.instancesLock.lock()
        Self.activeInstances.add(self)
        Self.instancesLock.unlock()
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
        guard let expected = currentServer else { return }
        try forgetPairing(ifCurrent: expected)
    }

    private func forgetPairing(ifCurrent expected: CompanionServerRecord) throws {
        try ensurePairingMutationAllowed()
        lock.lock()
        guard pairedServer == expected else {
            lock.unlock()
            return
        }
        do { try keychain.deleteValue(forKey: Self.keychainKey) }
        catch { lock.unlock(); throw error }
        pairedServer = nil
        let proxy = loopbackProxy
        loopbackProxy = nil
        let notify = onPairingChanged
        lock.unlock()
        proxy?.stop()
        invalidateApiSessions()
        notify?()
    }

    /// M02: Best-effort server-side revocation (`POST /api/dvr/unpair`) before forgetting local credentials.
    func unpairAsync() async throws {
        try ensurePairingMutationAllowed()
        if let server = currentServer {
            _ = try? await authorizedRequest(
                server: server,
                path: "/api/dvr/unpair",
                method: "POST",
                resourceTimeout: 3.0
            )
            try forgetPairing(ifCurrent: server)
        }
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
        guard cleanPin.count == 64 else {
            throw NSError(domain: "LanCompanion", code: -5, userInfo: [NSLocalizedDescriptionKey: "Expected server SHA-256 fingerprint must be 64 hex chars"])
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
        try Task.checkCancellation()
        try ensurePairingMutationAllowed()
        let (oldProxy, notify) = try lock.withLock {
            try keychain.writeString(str, forKey: Self.keychainKey)
            let previous = loopbackProxy
            loopbackProxy = nil
            pairedServer = record
            return (previous, onPairingChanged)
        }
        oldProxy?.stop()
        invalidateApiSessions()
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

    func fetchRecordings(
        server: CompanionServerRecord, confirmSchedule: Bool = false, resourceTimeout: TimeInterval? = nil
    ) async throws -> [CompanionRecordingItem] {
        let path = confirmSchedule ? "/api/dvr/recordings?confirmSchedule=true" : "/api/dvr/recordings"
        let (data, response) = try await authorizedRequest(
            server: server, path: path, method: "GET",
            resourceTimeout: confirmSchedule ? Self.scheduleRequestDeadline : resourceTimeout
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
        originDevice: String,
        server: CompanionServerRecord
    ) async throws -> CompanionRecordingItem {
        guard currentServer == server else {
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
                guard self.currentServer == server else { throw URLError(.cancelled) }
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
            // A compatible pre-existing slot may return its own recording ID.
            let matchesSlot = payload.applyPadding ||
                (receipt.startMs == payload.startMs && receipt.endMs == payload.endMs)
            let matchesRequest = receipt.id == payload.id ||
                (!payload.applyPadding && receipt.title == payload.title && !receipt.title.isEmpty)
            if matchesSlot && matchesRequest,
               let confirmed = confirmedSchedule(receipt, trims: payload.trims, from: receipt.appliedTrims ?? []) {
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
        guard acceptedStatuses.contains(main.status), main.endMs > main.startMs,
              AppleDvrBridge.sanitizedRecordingId(main.id) == main.id,
              !main.channelId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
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
            originDevice: originDevice,
            contentRating: item.contentRating
        )
    }

    /// A slow status request must not queue a mutation after the caller has released
    /// its row. Pin both stages to the original server, even if pairing changes.
    func removeRecording(
        id: String, server: CompanionServerRecord, cancelOnly: Bool, removal: RemoteRemovalDeadline
    ) async throws {
        try Task.checkCancellation()
        guard currentServer == server, let encoded = Self.encodedPathId(id) else {
            throw NSError(domain: "LanCompanion", code: -10, userInfo: [NSLocalizedDescriptionKey: "DVR pairing or recording changed. Refresh before deleting."])
        }
        let path = "/api/dvr/recordings/\(encoded)" + (cancelOnly ? "/cancel" : "")
        try await Self.confirmRemoval(
            id: id, removal: removal,
            submit: { budget in
                _ = try await self.authorizedRequest(
                    server: server, path: path, method: cancelOnly ? "POST" : "DELETE", resourceTimeout: budget
                )
            },
            readBack: { try await self.fetchRecordings(server: server, resourceTimeout: 3) }
        )
    }

    static func confirmRemoval(
        id: String,
        removal: RemoteRemovalDeadline,
        submit: (TimeInterval) async throws -> Void,
        readBack: () async throws -> [CompanionRecordingItem]
    ) async throws {
        guard let budget = removal.begin() else { throw URLError(.timedOut) }
        do {
            try await submit(budget)
        } catch let requestError {
            let ns = requestError as NSError
            if ns.domain == "LanCompanion", ns.code == 404 { return }
            // The listing is filtered by profile. A hidden row must never turn
            // an explicit refusal (in particular a 403) into a successful delete.
            if ns.domain == "LanCompanion", (400..<500).contains(ns.code) {
                throw requestError
            }
            // Check the same ID before declaring a retry safe. A completed/partial
            // item must survive an ambiguous cancellation, just like the initial lookup.
            guard let rows = try? await readBack() else {
                throw NSError(domain: "LanCompanion", code: -13, userInfo: [
                    NSLocalizedDescriptionKey: "Removal unconfirmed. Refresh Companion recordings before retrying."
                ])
            }
            if rows.contains(where: { $0.id == id }) { throw requestError }
        }
    }

    func cancelRecording(id: String, expectedServer: CompanionServerRecord? = nil) async throws {
        guard let server = currentServer, expectedServer == nil || expectedServer == server,
              let encId = Self.encodedPathId(id) else { return }
        _ = try await authorizedRequest(server: server, path: "/api/dvr/recordings/\(encId)/cancel", method: "POST")
    }

    /// D04: Builds the Companion stream request path, preferring immutable `segment` + `rev`
    /// query parameters over mutable numeric `part` indices whenever segment identity is available.
    static func buildCompanionStreamPath(
        encodedRecordingId: String,
        partIndex: Int,
        segmentId: String? = nil,
        manifestRevision: String? = nil,
        nestedRelPath: String? = nil
    ) -> String {
        let base: String
        if let rel = nestedRelPath, !rel.isEmpty {
            base = "/api/dvr/recordings/\(encodedRecordingId)/stream/\(rel)"
        } else {
            base = "/api/dvr/recordings/\(encodedRecordingId)/stream"
        }
        let cleanSeg = segmentId?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if !cleanSeg.isEmpty {
            let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "-_.~"))
            let encSeg = cleanSeg.addingPercentEncoding(withAllowedCharacters: allowed) ?? cleanSeg
            let cleanRev = manifestRevision?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            if !cleanRev.isEmpty {
                let encRev = cleanRev.addingPercentEncoding(withAllowedCharacters: allowed) ?? cleanRev
                return "\(base)?segment=\(encSeg)&rev=\(encRev)"
            }
            return "\(base)?segment=\(encSeg)"
        }
        return "\(base)?part=\(max(0, partIndex))"
    }

    /// D04: Classifies Companion stream HTTP status codes, separating confirmed missing/deleted
    /// NAS segments (`404`/`410`) from temporarily unreachable NAS/network failures (`502`/`503`).
    static func classifyStreamHttpStatus(_ statusCode: Int?) -> CompanionPartProbeResult {
        guard let code = statusCode else {
            return .transientUnavailable(httpStatus: nil)
        }
        switch code {
        case 200, 206:
            return .available
        case 404, 410:
            return .notFound
        case 409:
            return .conflict(httpStatus: code)
        default:
            return .transientUnavailable(httpStatus: code)
        }
    }

    /// D04: Builds an ordered list of Companion playback parts preserving exact `partIndex` slots
    /// and availability (`present`, `unreachable`, `absent`) without shifting part 1 into part 0.
    static func buildPlaybackParts(
        for item: CompanionRecordingItem,
        urlBuilder: (_ partIndex: Int, _ segmentId: String?, _ manifestRevision: String?) -> String?
    ) -> [ResolvedCompanionPlaybackPart] {
        let rev = item.manifestRevision?.trimmingCharacters(in: .whitespacesAndNewlines)
        let nonEmptyRev = (rev?.isEmpty == false) ? rev : nil
        if let segments = item.segments, !segments.isEmpty {
            var byIndex: [Int: CompanionSegmentItem] = [:]
            var count = 0
            for segment in segments {
                guard (0..<maxPlaybackParts).contains(segment.partIndex),
                      byIndex.updateValue(segment, forKey: segment.partIndex) == nil else { return [] }
                count = max(count, segment.partIndex + 1)
            }
            return (0..<count).map { index in
                let segment = byIndex[index]
                let cleanId = segment?.segmentId.trimmingCharacters(in: .whitespacesAndNewlines)
                let id = cleanId?.isEmpty == false ? cleanId : nil
                return ResolvedCompanionPlaybackPart(
                    partIndex: index,
                    segmentId: id,
                    manifestRevision: nonEmptyRev,
                    availability: segment?.parsedAvailability ?? .absent,
                    streamUrl: segment == nil ? nil : urlBuilder(index, id, nonEmptyRev)
                )
            }
        }
        let partCount: Int
        if let count = item.partCount {
            partCount = max(1, count)
        } else {
            let failures = max(0, item.failoverCount ?? 0)
            guard failures < maxPlaybackParts else { return [] }
            partCount = failures + 1
        }
        return countOnlyParts(count: partCount, revision: nonEmptyRev, urlBuilder: urlBuilder)
    }

    // Reject malformed counts and sparse indices before allocating. Never play a truncated prefix.
    static let maxPlaybackParts = 65_536

    static func countOnlyParts(
        count: Int, revision: String?, urlBuilder: (Int, String?, String?) -> String?
    ) -> [ResolvedCompanionPlaybackPart] {
        guard (1...maxPlaybackParts).contains(count) else { return [] }
        return (0..<count).map { index in
            ResolvedCompanionPlaybackPart(
                partIndex: index, segmentId: nil, manifestRevision: revision,
                availability: .present, streamUrl: urlBuilder(index, nil, revision)
            )
        }
    }

    /// D04: Probes a Companion recording segment/part distinguishing HTTP 404/410 (confirmed absent)
    /// from HTTP 502/503 / transient NAS or network outages so part 0 is never silently dropped.
    func probeRecordingPartStatus(
        id: String,
        partIndex: Int,
        segmentId: String? = nil,
        manifestRevision: String? = nil,
        expectedServer: CompanionServerRecord? = nil
    ) async -> CompanionPartProbeResult {
        guard partIndex >= 0,
              let server = currentServer,
              expectedServer == nil || expectedServer == server,
              let encId = Self.encodedPathId(id) else {
            return .transientUnavailable(httpStatus: nil)
        }
        do {
            let path = Self.buildCompanionStreamPath(
                encodedRecordingId: encId,
                partIndex: partIndex,
                segmentId: segmentId,
                manifestRevision: manifestRevision
            )
            _ = try await authorizedRequest(
                server: server,
                path: path,
                method: "HEAD",
                resourceTimeout: 2.0
            )
            return .available
        } catch {
            let ns = error as NSError
            if ns.domain == "LanCompanion" {
                return Self.classifyStreamHttpStatus(ns.code)
            }
            return .transientUnavailable(httpStatus: nil)
        }
    }

    /// Probes whether a specific Companion recording part index exists (`200`/`206` -> `true`, `404` -> `false`,
    /// unreachable/network/502/503 failure -> `nil`) using a short bounded `HEAD` request.
    func probeRecordingPartExists(
        id: String,
        partIndex: Int,
        expectedServer: CompanionServerRecord? = nil
    ) async -> Bool? {
        switch await probeRecordingPartStatus(id: id, partIndex: partIndex, expectedServer: expectedServer) {
        case .available: return true
        case .notFound: return false
        case .conflict, .transientUnavailable: return nil
        }
    }

    func revokeLoopbackStreams() {
        lock.lock()
        let proxy = loopbackProxy
        loopbackProxy = nil
        lock.unlock()
        proxy?.stop()
    }

    func isRegisteredLoopbackUrl(_ url: URL) -> Bool {
        lock.lock()
        let proxy = loopbackProxy
        lock.unlock()
        if proxy?.isRegisteredLoopbackUrl(url) == true {
            return true
        }
        guard self === Self.shared else { return false }
        Self.instancesLock.lock()
        let others = Self.activeInstances.allObjects.filter { $0 !== self }
        Self.instancesLock.unlock()
        return others.contains { $0.isRegisteredLoopbackUrl(url) }
    }

    /// Starts or returns a localhost loopback proxy URL that authenticates with the Windows PC
    /// using the pinned TLS certificate + Bearer token so AVPlayer/MPVKit can stream seamlessly.
    func playbackLoopbackUrl(
        recordingId: String,
        partIndex: Int = 0,
        segmentId: String? = nil,
        manifestRevision: String? = nil,
        expectedServer: CompanionServerRecord? = nil
    ) -> String? {
        guard partIndex >= 0, let safeId = Self.encodedPathId(recordingId) else { return nil }
        return withPlaybackProxy(expectedServer: expectedServer) { proxy, server in
            proxy.registerStreamUrl(
                server: server, recordingId: safeId, partIndex: partIndex,
                segmentId: segmentId, manifestRevision: manifestRevision
            )
        }
    }

    /// One listener bind and one cached route per recording. Each HTTP request resolves
    /// just its own segment from the immutable manifest, including seeks and retries.
    func playbackManifest(
        recordingId: String, item: CompanionRecordingItem?, count: Int, expectedServer: CompanionServerRecord
    ) -> [ResolvedCompanionPlaybackPart]? {
        guard let safeId = Self.encodedPathId(recordingId), !Task.isCancelled else { return nil }
        let parts: [ResolvedCompanionPlaybackPart]
        if let item, item.segments?.isEmpty == false || count <= 0 {
            parts = Self.buildPlaybackParts(for: item) { _, _, _ in nil }
        } else {
            parts = Self.countOnlyParts(count: count, revision: item?.manifestRevision) { _, _, _ in nil }
        }
        guard !parts.isEmpty else { return nil }
        return withPlaybackProxy(expectedServer: expectedServer) { proxy, server in
            proxy.registerManifest(server: server, recordingId: safeId, parts: parts)
        }
    }

    private func withPlaybackProxy<T>(
        expectedServer: CompanionServerRecord?,
        register: (CompanionLoopbackStreamProxy, CompanionServerRecord) -> T?
    ) -> T? {
        lock.lock()
        guard let server = pairedServer, expectedServer == nil || expectedServer == server else {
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
        guard let result = register(proxy, server) else { return nil }
        lock.lock()
        let stillActive = (loopbackProxy === proxy && pairedServer == server)
        lock.unlock()
        return stillActive ? result : nil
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
        let lease = pooledApiSession(for: server, resourceTimeout: resourceTimeout)
        defer { withExtendedLifetime(lease) {} }
        let session = lease.session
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
            let trimmedMsg = decodedErr?.error?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let reason = trimmedMsg.isEmpty ? "Companion HTTP \(http.statusCode)" : trimmedMsg
            var userInfo: [String: Any] = [NSLocalizedDescriptionKey: reason]
            if let code = decodedErr?.code?.trimmingCharacters(in: .whitespacesAndNewlines), !code.isEmpty {
                userInfo[Self.errorCodeUserInfoKey] = code
            }
            throw NSError(domain: "LanCompanion", code: http.statusCode, userInfo: userInfo)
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
        AppleNetworkAddressPolicy.validatedLanHostForUrl(rawHost, allowLoopback: true)
    }
}

/// Fail-closed certificate-fingerprint-pinning `URLSessionDelegate` & `URLSessionTaskDelegate`.
/// Requires a full 64-hex-char SHA-256 leaf fingerprint (constant-time comparison) on all authenticated
/// calls, refuses all HTTP redirects (preventing 302 cleartext pinning bypass), and only allows unpinned
/// certificate capture when `allowTrustOnFirstUseProbe == true`.
final class CompanionPinnedSessionDelegate: NSObject, URLSessionDelegate, URLSessionTaskDelegate, @unchecked Sendable {
    private let expectedNormalizedHex: String?
    private let allowTrustOnFirstUseProbe: Bool
    private let lock = NSLock()
    private var _observedFingerprintHex: String?

    var observedFingerprintHex: String? {
        lock.lock()
        defer { lock.unlock() }
        return _observedFingerprintHex
    }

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
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        // Unconditionally refuse HTTP redirects on pinned Companion TLS sessions so a 302 to
        // http:// or an unpinned host can never bypass certificate pinning or leak Bearer tokens.
        completionHandler(nil)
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
        _observedFingerprintHex = hex
        lock.unlock()

        if evaluateCertificateFingerprintDecision(observedSha256Hex: hex) {
            completionHandler(.useCredential, URLCredential(trust: trust))
        } else {
            completionHandler(.cancelAuthenticationChallenge, nil)
        }
    }

    func evaluateCertificateFingerprintDecision(observedSha256Hex: String) -> Bool {
        let hex = observedSha256Hex.filter { $0.isHexDigit }.uppercased()
        guard hex.count == 64 else { return false }
        if let expected = expectedNormalizedHex {
            guard expected.count == 64 else { return false }
            return AppleNetworkAddressPolicy.constantTimeEqual(expected, hex)
        }
        // Fail closed unless caller explicitly opted into unauthenticated TOFU certificate probing.
        return allowTrustOnFirstUseProbe
    }
}

private final class DiscoveryCancellationBox: @unchecked Sendable {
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

private final class BonjourServiceDiscovery: @unchecked Sendable {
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
    private var seenEndpoints: Set<NWEndpoint> = []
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

        nwBrowser.browseResultsChangedHandler = { [weak self] _, changes in
            self?.handleChanges(changes)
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

    private func handleChanges(_ changes: Set<NWBrowser.Result.Change>) {
        var addedResults: [NWBrowser.Result] = []
        for change in changes {
            switch change {
            case .added(let result):
                addedResults.append(result)
            case .changed(old: _, new: let result, flags: _):
                addedResults.append(result)
            case .removed, .identical:
                break
            @unknown default:
                break
            }
        }
        for result in addedResults {
            guard case let .service(name: svcName, type: _, domain: _, interface: _) = result.endpoint else {
                continue
            }
            lock.lock()
            if state == .finished || !seenEndpoints.insert(result.endpoint).inserted {
                lock.unlock()
                continue
            }
            let conn = NWConnection(to: result.endpoint, using: .tcp)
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
private final class CompanionLoopbackStreamProxy: @unchecked Sendable {
    private static let maxRegisteredRoutes = 32
    private static let maxConcurrentConnections = 16
    private static let maxHeaderBytes = 16 * 1024
    private static let headerReadTimeoutSec: TimeInterval = 5.0

    private struct StreamTarget {
        let server: CompanionServerRecord
        let recordingId: String
        let partIndex: Int
        let segmentId: String?
        let manifestRevision: String?
    }

    private var server: AppleLoopbackHttpServer!
    private var isStopped = false
    private let token = UUID().uuidString.replacingOccurrences(of: "-", with: "")
    private enum Route {
        case single(StreamTarget)
        case manifest(CompanionServerRecord, String, [ResolvedCompanionPlaybackPart])
    }

    private var targets: [String: Route] = [:]
    private var targetOrder: [String] = []
    private var activeRelays: [ObjectIdentifier: CompanionStreamingRelayDelegate] = [:]
    private let condition = NSCondition()

    init() {
        self.server = AppleLoopbackHttpServer(
            queueLabel: "com.dialbird.companion.proxy",
            qos: .userInitiated,
            maxHeaderBytes: Self.maxHeaderBytes,
            headerReadTimeoutSec: Self.headerReadTimeoutSec,
            maxConcurrentConnections: Self.maxConcurrentConnections,
            onConnectionClosed: { [weak self] connId in
                self?.removeTrackedRelay(connId)
            },
            onRequest: { [weak self] conn, connId, headerData in
                self?.dispatchParsedRequest(conn: conn, connId: connId, headerData: headerData)
            }
        )
    }

    func start() {
        condition.lock()
        let stopped = isStopped
        condition.unlock()
        guard !stopped else { return }
        server.start()
    }

    func stop() {
        condition.lock()
        isStopped = true
        targets.removeAll()
        targetOrder.removeAll()
        let relays = Array(activeRelays.values)
        activeRelays.removeAll()
        condition.unlock()

        server.stop()
        relays.forEach { $0.cancelRelay() }
    }

    func registerStreamUrl(
        server record: CompanionServerRecord,
        recordingId: String,
        partIndex: Int,
        segmentId: String? = nil,
        manifestRevision: String? = nil
    ) -> String? {
        condition.lock()
        let stopped = isStopped
        condition.unlock()
        guard !stopped else { return nil }

        // Recover cleanly if iOS background suspension cancelled/failed the previous NWListener.
        let p = self.server.ensureBoundPort(timeoutSeconds: 5.0)
        guard p != 0 else { return nil }

        condition.lock()
        guard !isStopped else {
            condition.unlock()
            return nil
        }
        let key = "\(token)/\(recordingId)/\(partIndex)"
        installLocked(.single(StreamTarget(
            server: record, recordingId: recordingId, partIndex: partIndex,
            segmentId: segmentId, manifestRevision: manifestRevision
        )), key: key)
        condition.unlock()
        return "http://127.0.0.1:\(p)/\(key)/stream.ts"
    }

    func registerManifest(
        server record: CompanionServerRecord, recordingId: String, parts: [ResolvedCompanionPlaybackPart]
    ) -> [ResolvedCompanionPlaybackPart]? {
        guard !Task.isCancelled else { return nil }
        let port = server.ensureBoundPort(timeoutSeconds: 5.0)
        guard port != 0, !Task.isCancelled else { return nil }
        // Keep the legacy count-only URL shape, but never retarget an immutable segment URL.
        let scoped = parts.contains { $0.manifestRevision != nil || $0.segmentId != nil }
        let routeId = scoped ? UUID().uuidString : recordingId
        let key = "\(token)/\(routeId)"
        condition.lock()
        guard !isStopped else { condition.unlock(); return nil }
        installLocked(.manifest(record, recordingId, parts), key: key)
        condition.unlock()
        return parts.map { part in
            ResolvedCompanionPlaybackPart(
                partIndex: part.partIndex, segmentId: part.segmentId,
                manifestRevision: part.manifestRevision, availability: part.availability,
                streamUrl: "http://127.0.0.1:\(port)/\(key)/\(part.partIndex)/stream.ts"
            )
        }
    }

    private func installLocked(_ route: Route, key: String) {
        targetOrder.removeAll { $0 == key }
        while targetOrder.count >= Self.maxRegisteredRoutes {
            targets.removeValue(forKey: targetOrder.removeFirst())
        }
        targetOrder.append(key)
        targets[key] = route
    }

    private func targetLocked(_ components: [String]) -> StreamTarget? {
        let prefix = "\(components[0])/\(components[1])"
        if case let .single(target)? = targets["\(prefix)/\(components[2])"] { return target }
        guard case let .manifest(record, recordingId, parts)? = targets[prefix],
              let index = Int(components[2]), parts.indices.contains(index),
              parts[index].availability != .absent else { return nil }
        let part = parts[index]
        return StreamTarget(
            server: record, recordingId: recordingId, partIndex: part.partIndex,
            segmentId: part.segmentId, manifestRevision: part.manifestRevision
        )
    }

    func isRegisteredLoopbackUrl(_ url: URL) -> Bool {
        guard url.scheme?.lowercased() == "http", url.host == "127.0.0.1" else { return false }
        let comps = url.path.split(separator: "/").map(String.init)
        guard comps.count >= 4 else { return false }
        let activePort = server.currentPort
        condition.lock()
        let matches = !isStopped && activePort != 0 && url.port == Int(activePort) &&
            AppleNetworkAddressPolicy.constantTimeEqual(comps[0], token) &&
            targetLocked(comps) != nil
        condition.unlock()
        return matches
    }

    private func removeTrackedRelay(_ connId: ObjectIdentifier) {
        condition.lock()
        let relay = activeRelays.removeValue(forKey: connId)
        condition.unlock()
        relay?.cancelRelay()
    }

    private func dispatchParsedRequest(conn: NWConnection, connId: ObjectIdentifier, headerData: Data) {
        guard let parsed = AppleLoopbackHttpServer.parseRequest(from: headerData) else {
            conn.cancel()
            return
        }
        let method = parsed.method
        let reqPath = parsed.rawTarget.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false).first
            .map { String($0).trimmingCharacters(in: CharacterSet(charactersIn: "/")) } ?? ""
        let pathParts = reqPath.split(separator: "/", omittingEmptySubsequences: false).map(String.init)
        guard pathParts.count >= 4, AppleNetworkAddressPolicy.constantTimeEqual(pathParts[0], token) else {
            AppleLoopbackHttpServer.sendErrorAndClose(conn: conn, status: "403 Forbidden")
            return
        }
        let tailSegments = Array(pathParts.dropFirst(3))
        // H13: validate optional nested HLS child segment/playlist path (reject traversal).
        let isTopLevel = tailSegments.count == 1 && (tailSegments[0] == "stream.ts" || tailSegments[0] == "stream.m3u8")
        var nestedRelPath: String? = nil
        if !isTopLevel {
            let safe = tailSegments.allSatisfy { seg in
                !seg.isEmpty && seg != "." && seg != ".." && !seg.contains("\\") &&
                    !(seg.removingPercentEncoding?.contains("..") ?? true) &&
                    !(seg.removingPercentEncoding?.contains("\\") ?? true)
            }
            guard safe else {
                AppleLoopbackHttpServer.sendErrorAndClose(conn: conn, status: "400 Bad Request")
                return
            }
            nestedRelPath = tailSegments.joined(separator: "/")
        }
        condition.lock()
        let stopped = isStopped
        let entry = stopped ? nil : targetLocked(pathParts)
        condition.unlock()
        guard let entry, (method == "GET" || method == "HEAD") else {
            let status = entry == nil ? "404 Not Found" : "405 Method Not Allowed"
            AppleLoopbackHttpServer.sendErrorAndClose(conn: conn, status: status)
            return
        }
        let rangeHeader = parsed.headerValue("range")
        relayRemoteStream(
            conn: conn,
            connId: connId,
            method: method,
            server: entry.server,
            recordingId: entry.recordingId,
            partIndex: entry.partIndex,
            segmentId: entry.segmentId,
            manifestRevision: entry.manifestRevision,
            nestedRelPath: nestedRelPath,
            localRoutePrefix: "/\(key)/",
            rangeHeader: rangeHeader
        )
    }

    private func relayRemoteStream(
        conn: NWConnection,
        connId: ObjectIdentifier,
        method: String,
        server: CompanionServerRecord,
        recordingId: String,
        partIndex: Int,
        segmentId: String? = nil,
        manifestRevision: String? = nil,
        nestedRelPath: String? = nil,
        localRoutePrefix: String,
        rangeHeader: String?
    ) {
        let upstreamPath = LanDvrCompanionClient.buildCompanionStreamPath(
            encodedRecordingId: recordingId,
            partIndex: partIndex,
            segmentId: segmentId,
            manifestRevision: manifestRevision,
            nestedRelPath: nestedRelPath
        )
        guard let urlHost = LanDvrCompanionClient.validatedLanHostForUrl(server.host),
              let url = URL(string: "https://\(urlHost):\(server.port)\(upstreamPath)") else {
            conn.cancel()
            return
        }
        var req = URLRequest(url: url, timeoutInterval: 30)
        req.httpMethod = method
        req.setValue("Bearer \(server.bearerToken)", forHTTPHeaderField: "Authorization")
        req.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        if let rangeHeader {
            req.setValue(rangeHeader, forHTTPHeaderField: "Range")
        }
        let relay = CompanionStreamingRelayDelegate(
            conn: conn,
            expectedFingerprintHex: server.serverFingerprint,
            recordingId: recordingId,
            localRoutePrefix: localRoutePrefix,
            isLikelyPlaylistPath: nestedRelPath?.lowercased().hasSuffix(".m3u8") == true,
            originalRequest: req
        )
        condition.lock()
        if isStopped {
            condition.unlock()
            relay.cancelRelay()
            return
        }
        activeRelays[connId] = relay
        condition.unlock()

        let session = URLSession(configuration: .ephemeral, delegate: relay, delegateQueue: nil)
        let task = session.dataTask(with: req)
        relay.attach(session: session, task: task)
        task.resume()
    }
}

private final class CompanionStreamingRelayDelegate: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private static let maxBufferedPlaylistBytes = 4 * 1024 * 1024
    private let conn: NWConnection
    private let pinDelegate: CompanionPinnedSessionDelegate
    private let recordingId: String
    private let localRoutePrefix: String
    private let isLikelyPlaylistPath: Bool
    private let originalRequest: URLRequest
    private let stateLock = NSLock()
    private weak var session: URLSession?
    private weak var task: URLSessionDataTask?
    private let sendQueue = DispatchQueue(label: "com.dialbird.companion.relay.send")
    private var headersSent = false
    private var bufferingPlaylist = false
    private var didRetryUnrangedPlaylist = false
    private var bufferedStatusCode = 200
    private var bufferedContentType = "application/vnd.apple.mpegurl; charset=utf-8"
    private var playlistBuffer = Data()
    private let sendBudget = AppleProxySendBudget()
    private var isCancelled = false

    init(
        conn: NWConnection,
        expectedFingerprintHex: String,
        recordingId: String,
        localRoutePrefix: String,
        isLikelyPlaylistPath: Bool,
        originalRequest: URLRequest
    ) {
        self.conn = conn
        self.recordingId = recordingId
        self.localRoutePrefix = localRoutePrefix
        self.isLikelyPlaylistPath = isLikelyPlaylistPath
        self.originalRequest = originalRequest
        self.pinDelegate = CompanionPinnedSessionDelegate(
            expectedFingerprintHex: expectedFingerprintHex,
            allowTrustOnFirstUseProbe: false
        )
        super.init()
    }

    private static func isFullContentRange(_ header: String?) -> Bool {
        guard let raw = header?.trimmingCharacters(in: .whitespacesAndNewlines),
              raw.lowercased().hasPrefix("bytes ") else { return false }
        let spec = raw.dropFirst(6).trimmingCharacters(in: .whitespaces)
        let parts = spec.split(separator: "/", maxSplits: 1)
        guard parts.count == 2,
              let total = Int64(parts[1]),
              total > 0 else { return false }
        let bounds = parts[0].split(separator: "-", maxSplits: 1)
        guard bounds.count == 2,
              let start = Int64(bounds[0]),
              let end = Int64(bounds[1]) else { return false }
        return start == 0 && end == total - 1
    }

    private func makeUnrangedPlaylistRetryRequest() -> URLRequest? {
        stateLock.lock()
        if didRetryUnrangedPlaylist || isCancelled {
            stateLock.unlock()
            return nil
        }
        didRetryUnrangedPlaylist = true
        stateLock.unlock()
        var retryReq = originalRequest
        retryReq.setValue(nil, forHTTPHeaderField: "Range")
        return retryReq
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
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        pinDelegate.urlSession(
            session,
            task: task,
            willPerformHTTPRedirection: response,
            newRequest: request,
            completionHandler: completionHandler
        )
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
        let contentType = http.value(forHTTPHeaderField: "Content-Type") ?? "video/mp2t"
        let looksLikePlaylist = contentType.lowercased().contains("mpegurl") || isLikelyPlaylistPath
        // H29: CompanionStreamHandler answers HTTP 206 to libavformat's default `Range: bytes=0-`.
        // Treat 200 or full-body 206 playlists as rewriteable playlists (always replying 200 OK);
        // if a partial 206 playlist slice arrives, re-request upstream without Range.
        let isPlaylist200 = http.statusCode == 200 && looksLikePlaylist
        let isPlaylist206 = http.statusCode == 206 && looksLikePlaylist
        if isPlaylist200 || isPlaylist206 {
            let isFull206 = isPlaylist206 && Self.isFullContentRange(http.value(forHTTPHeaderField: "Content-Range"))
            if isPlaylist206 && !isFull206 {
                if let retryReq = makeUnrangedPlaylistRetryRequest() {
                    let retryTask = session.dataTask(with: retryReq)
                    stateLock.lock()
                    let cancelled = isCancelled
                    if !cancelled {
                        self.task = retryTask
                    }
                    stateLock.unlock()
                    completionHandler(.cancel)
                    if !cancelled {
                        retryTask.resume()
                    }
                    return
                }
                // Second partial 206 after unranged retry: fail closed instead of serving truncated slice as 200 OK.
                stateLock.lock()
                let alreadyHandled = headersSent || isCancelled
                headersSent = true
                stateLock.unlock()
                completionHandler(.cancel)
                if !alreadyHandled {
                    sendQueue.async { [conn = self.conn] in
                        let errHdr = Data("HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n".utf8)
                        conn.send(content: errHdr, contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { _ in
                            conn.cancel()
                        })
                    }
                }
                return
            }
            stateLock.lock()
            bufferingPlaylist = true
            bufferedStatusCode = 200
            bufferedContentType = contentType
            let cancelled = isCancelled
            stateLock.unlock()
            completionHandler(cancelled ? .cancel : .allow)
            return
        }
        let reason = HTTPURLResponse.localizedString(forStatusCode: http.statusCode)
        var hdr = "HTTP/1.1 \(http.statusCode) \(reason)\r\n"
        hdr += "Content-Type: \(contentType)\r\n"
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
        stateLock.lock()
        let isBuffering = bufferingPlaylist
        if isBuffering {
            if playlistBuffer.count + data.count > Self.maxBufferedPlaylistBytes {
                stateLock.unlock()
                cancelRelay()
                return
            }
            playlistBuffer.append(data)
            stateLock.unlock()
            return
        }
        stateLock.unlock()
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

    private func rewriteCompanionHlsPlaylist(_ text: String) -> String {
        let encodedId = recordingId.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? recordingId
        let prefixes = [
            "/api/dvr/recordings/\(encodedId)/stream/",
            "/api/dvr/recordings/\(recordingId)/stream/"
        ]
        func rewriteUri(_ raw: String) -> String {
            for pfx in prefixes {
                if raw.hasPrefix(pfx) {
                    let tail = String(raw.dropFirst(pfx.count))
                    let relPath = tail.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? tail
                    return "\(localRoutePrefix)\(relPath)"
                }
            }
            return raw
        }
        return text.components(separatedBy: "\n").map { rawLine in
            let line = rawLine.trimmingCharacters(in: CharacterSet(charactersIn: "\r"))
            if line.isEmpty { return rawLine }
            if line.hasPrefix("#") {
                guard let range = line.range(of: "URI=\"") else { return line }
                let after = line[range.upperBound...]
                guard let endQuote = after.firstIndex(of: "\"") else { return line }
                let origUri = String(after[..<endQuote])
                let rewritten = rewriteUri(origUri)
                return String(line[..<range.upperBound]) + rewritten + String(after[endQuote...])
            }
            return rewriteUri(line)
        }.joined(separator: "\n")
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        stateLock.lock()
        // Ignore completion of a superseded task (e.g., partial 206 playlist cancelled in favor of unranged retry).
        if let activeTask = self.task, activeTask !== task {
            stateLock.unlock()
            return
        }
        let sentHeaders = headersSent
        let wasBuffering = bufferingPlaylist
        let statusCode = bufferedStatusCode
        let contentType = bufferedContentType
        let rawPlaylist = playlistBuffer
        let cancelled = isCancelled
        stateLock.unlock()
        guard !cancelled else {
            session.finishTasksAndInvalidate()
            return
        }
        sendQueue.async { [weak self, conn = self.conn] in
            guard let self else { return }
            if error != nil && !sentHeaders {
                conn.send(content: Data("HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n".utf8), completion: .contentProcessed { _ in
                    conn.cancel()
                })
            } else if wasBuffering {
                let text = String(data: rawPlaylist, encoding: .utf8) ?? ""
                let rewritten = self.rewriteCompanionHlsPlaylist(text)
                let bodyData = Data(rewritten.utf8)
                let reason = HTTPURLResponse.localizedString(forStatusCode: statusCode)
                var hdr = "HTTP/1.1 \(statusCode) \(reason)\r\n"
                hdr += "Content-Type: \(contentType)\r\n"
                hdr += "Content-Length: \(bodyData.count)\r\n"
                hdr += "Connection: close\r\n\r\n"
                var full = Data(hdr.utf8)
                full.append(bodyData)
                conn.send(content: full, contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { _ in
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
