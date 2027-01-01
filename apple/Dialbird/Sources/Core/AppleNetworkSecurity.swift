import Foundation
import Darwin
import Network
import DialbirdCore

/// Thread-safe box for transferring values across async/callback boundaries without data races.
final class LockedBox<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var value: T?

    init(_ initial: T? = nil) {
        self.value = initial
    }

    func set(_ newValue: T) {
        lock.lock()
        value = newValue
        lock.unlock()
    }

    func get() -> T? {
        lock.lock()
        defer { lock.unlock() }
        return value
    }

    func take() -> T? {
        lock.lock()
        defer { lock.unlock() }
        let snapshot = value
        value = nil
        return snapshot
    }
}

/// Explicit Sendable transport wrapper for immutable KMP/Objective-C values crossing `@Sendable`
/// Swift concurrency boundaries under `SWIFT_STRICT_CONCURRENCY = targeted`.
struct UncheckedSendable<Value>: @unchecked Sendable {
    let value: Value
}

/// Shared `NWPathMonitor` broadcaster invalidating DNS caches, pinned SOCKS5 routes, and
/// pooled `URLSession`s whenever active network interfaces, gateways, or path status change.
/// Also serves as the single consolidated `NWPathMonitor` for `AppModel` and `AppleVodDownloadManager` (`A-BUG-3`).
final class AppleNetworkPathObserver: @unchecked Sendable {
    static let shared = AppleNetworkPathObserver()

    struct PathSnapshot: Equatable, Sendable {
        let status: NWPath.Status
        let usesWifi: Bool
        let usesEthernet: Bool
        let usesCellular: Bool
        let isExpensive: Bool
        let isConstrained: Bool

        var isOnline: Bool { status != .unsatisfied }

        var isUnmeteredWifiOrEthernet: Bool {
            status == .satisfied && (usesWifi || usesEthernet) && !isExpensive && !isConstrained
        }

        var appSignature: String {
            let iface: String
            if usesWifi { iface = "wifi" }
            else if usesEthernet { iface = "eth" }
            else if usesCellular { iface = "cell" }
            else { iface = "other" }
            return "\(status)|\(iface)|\(isExpensive)|\(isConstrained)"
        }

        init(
            status: NWPath.Status,
            usesWifi: Bool,
            usesEthernet: Bool,
            usesCellular: Bool = false,
            isExpensive: Bool,
            isConstrained: Bool
        ) {
            self.status = status
            self.usesWifi = usesWifi
            self.usesEthernet = usesEthernet
            self.usesCellular = usesCellular
            self.isExpensive = isExpensive
            self.isConstrained = isConstrained
        }

        init(path: NWPath) {
            self.init(
                status: path.status,
                usesWifi: path.usesInterfaceType(.wifi),
                usesEthernet: path.usesInterfaceType(.wiredEthernet),
                usesCellular: path.usesInterfaceType(.cellular),
                isExpensive: path.isExpensive,
                isConstrained: path.isConstrained
            )
        }
    }

    private struct PathSignature: Equatable {
        let status: NWPath.Status
        let interfaces: [String]
        let gateways: [String]
        let isExpensive: Bool
        let isConstrained: Bool
        let supportsIPv4: Bool
        let supportsIPv6: Bool

        init(path: NWPath) {
            self.status = path.status
            self.interfaces = path.availableInterfaces
                .map { "\($0.name):\(String(describing: $0.type))" }
                .sorted()
            self.gateways = path.gateways
                .map { String(describing: $0) }
                .sorted()
            self.isExpensive = path.isExpensive
            self.isConstrained = path.isConstrained
            self.supportsIPv4 = path.supportsIPv4
            self.supportsIPv6 = path.supportsIPv6
        }
    }

    private let condition = NSCondition()
    private let queue = DispatchQueue(label: "com.dialbird.network.path-monitor", qos: .utility)
    private var monitor: NWPathMonitor?
    private var hasInitialSignature = false
    private var lastSignature: PathSignature?
    private var lastSnapshot: PathSnapshot?
    private var observers: [UUID: () -> Void] = [:]
    private var pathObservers: [UUID: @Sendable (PathSnapshot, Bool) -> Void] = [:]

    private func ensureMonitorStartedLocked() {
        guard monitor == nil else { return }
        let newMonitor = NWPathMonitor()
        newMonitor.pathUpdateHandler = { [weak self] path in
            self?.handlePathUpdate(path)
        }
        monitor = newMonitor
        newMonitor.start(queue: queue)
    }

    func addObserver(_ handler: @escaping () -> Void) -> UUID {
        let id = UUID()
        condition.lock()
        observers[id] = handler
        ensureMonitorStartedLocked()
        condition.unlock()
        return id
    }

    /// Registers a path observer that optionally receives the current/initial `PathSnapshot`
    /// (`isInitial == true`) as well as subsequent transitions (`isInitial == false`).
    func addPathObserver(
        deliverInitial: Bool = true,
        _ handler: @escaping @Sendable (PathSnapshot, Bool) -> Void
    ) -> UUID {
        let id = UUID()
        condition.lock()
        pathObservers[id] = handler
        ensureMonitorStartedLocked()
        let existing = deliverInitial ? lastSnapshot : nil
        condition.unlock()
        if let existing {
            handler(existing, true)
        }
        return id
    }

    func removeObserver(_ id: UUID) {
        condition.lock()
        observers.removeValue(forKey: id)
        pathObservers.removeValue(forKey: id)
        condition.unlock()
    }

    func currentSnapshot() -> PathSnapshot? {
        condition.lock()
        ensureMonitorStartedLocked()
        let snap = lastSnapshot
        condition.unlock()
        return snap
    }

    /// Waits briefly off-main for the initial `NWPathMonitor` callback so cold-start checks never race
    /// against an uninitialized default. Never blocks the main thread.
    func awaitInitialSnapshot(timeoutSec: TimeInterval = 0.15) -> PathSnapshot? {
        condition.lock()
        ensureMonitorStartedLocked()
        if let snap = lastSnapshot {
            condition.unlock()
            return snap
        }
        if Thread.isMainThread || timeoutSec <= 0 {
            condition.unlock()
            return nil
        }
        let deadline = Date().addingTimeInterval(timeoutSec)
        while lastSnapshot == nil {
            if !condition.wait(until: deadline) {
                break
            }
        }
        let snap = lastSnapshot
        condition.unlock()
        return snap
    }

    private func handlePathUpdate(_ path: NWPath) {
        let signature = PathSignature(path: path)
        let snapshot = PathSnapshot(path: path)
        var changeCallbacks: [() -> Void] = []
        var snapshotCallbacks: [@Sendable (PathSnapshot, Bool) -> Void] = []
        let isInitial: Bool

        condition.lock()
        let prevSnapshot = lastSnapshot
        lastSnapshot = snapshot
        if !hasInitialSignature {
            hasInitialSignature = true
            lastSignature = signature
            isInitial = true
            snapshotCallbacks = Array(pathObservers.values)
            condition.broadcast()
            condition.unlock()
            snapshotCallbacks.forEach { $0(snapshot, true) }
            return
        }
        isInitial = false
        let signatureChanged = (signature != lastSignature)
        let snapshotChanged = (snapshot != prevSnapshot)
        if signatureChanged {
            lastSignature = signature
            changeCallbacks = Array(observers.values)
        }
        if signatureChanged || snapshotChanged {
            snapshotCallbacks = Array(pathObservers.values)
        }
        condition.broadcast()
        condition.unlock()

        changeCallbacks.forEach { $0() }
        snapshotCallbacks.forEach { $0(snapshot, isInitial) }
    }
}

/// Bounded LRU positive DNS cache with monotonic TTL (default 240 s) and `NWPathMonitor` invalidation.
/// System, LAN-allowed, and each public DoH provider have separate cache entries.
final class AppleDnsCache: @unchecked Sendable {
    static let shared = AppleDnsCache()
    static let defaultTtlSeconds: TimeInterval = 240.0
    static let defaultMaxEntries: Int = 256

    private struct CacheKey: Hashable {
        let normalizedHost: String
        let allowPrivateLan: Bool
        let dohProviderId: String?
    }

    private struct CacheEntry {
        let ips: [String]
        let expiresAtUptime: TimeInterval
        var lastUsedSeq: UInt64
    }

    private let ttlSeconds: TimeInterval
    private let maxEntries: Int
    private let now: () -> TimeInterval
    private let lock = NSLock()
    private var entries: [CacheKey: CacheEntry] = [:]
    private var generation: UInt64 = 0
    private var nextSeq: UInt64 = 0
    private var pathObserverToken: UUID?

    init(
        ttlSeconds: TimeInterval = AppleDnsCache.defaultTtlSeconds,
        maxEntries: Int = AppleDnsCache.defaultMaxEntries,
        now: @escaping () -> TimeInterval = { ProcessInfo.processInfo.systemUptime },
        observeNetworkPath: Bool = true
    ) {
        self.ttlSeconds = max(0, ttlSeconds)
        self.maxEntries = max(1, maxEntries)
        self.now = now
        if observeNetworkPath {
            self.pathObserverToken = AppleNetworkPathObserver.shared.addObserver { [weak self] in
                self?.invalidateAll()
            }
        }
    }

    deinit {
        if let pathObserverToken {
            AppleNetworkPathObserver.shared.removeObserver(pathObserverToken)
        }
    }

    var count: Int {
        lock.lock()
        defer { lock.unlock() }
        return entries.count
    }

    func currentGeneration() -> UInt64 {
        lock.lock()
        defer { lock.unlock() }
        return generation
    }

    func get(host: String, allowPrivateLan: Bool, dohProviderId: String? = nil) -> [String]? {
        guard ttlSeconds > 0 else { return nil }
        let key = CacheKey(normalizedHost: host, allowPrivateLan: allowPrivateLan, dohProviderId: dohProviderId)
        let current = now()
        lock.lock()
        defer { lock.unlock() }
        guard var entry = entries[key] else { return nil }
        if current >= entry.expiresAtUptime {
            entries.removeValue(forKey: key)
            return nil
        }
        nextSeq &+= 1
        entry.lastUsedSeq = nextSeq
        entries[key] = entry
        return entry.ips
    }

    func set(
        host: String, allowPrivateLan: Bool, ips: [String], expectedGeneration: UInt64, dohProviderId: String? = nil
    ) {
        guard ttlSeconds > 0, !ips.isEmpty else { return }
        let key = CacheKey(normalizedHost: host, allowPrivateLan: allowPrivateLan, dohProviderId: dohProviderId)
        let current = now()
        lock.lock()
        defer { lock.unlock() }
        guard generation == expectedGeneration else { return }
        if entries[key] == nil && entries.count >= maxEntries {
            entries = entries.filter { current < $0.value.expiresAtUptime }
            while entries.count >= maxEntries {
                guard let eldestKey = entries.min(by: { $0.value.lastUsedSeq < $1.value.lastUsedSeq })?.key else {
                    break
                }
                entries.removeValue(forKey: eldestKey)
            }
        }
        nextSeq &+= 1
        entries[key] = CacheEntry(
            ips: ips,
            expiresAtUptime: current + ttlSeconds,
            lastUsedSeq: nextSeq
        )
    }

    func invalidateAll() {
        lock.lock()
        generation &+= 1
        entries.removeAll()
        lock.unlock()
    }
}

/// Unified host/IP validation, embedded-IPv4 extraction (`::ffff:`, NAT64, 6to4, Teredo, ISATAP),
/// IPv6 zone stripping, ambiguous numeric IPv4 rejection, DNS resolution, and constant-time
/// secret comparison shared across `AppleLocalTransportProxy`, `LanDvrCompanionClient`,
/// `AppleSmbClient`, `OriginScopedRedirectDelegate`, and `TopShelfContentProvider`.
enum AppleNetworkAddressPolicy {
    struct Ipv4Classification {
        let isLoopbackOrMetadata: Bool
        let isPrivateOrLan: Bool
        let isLoopback: Bool
        let isCloudMetadata: Bool
    }

    static func constantTimeEqual(_ lhs: Data, _ rhs: Data) -> Bool {
        guard lhs.count == rhs.count else { return false }
        var diff: UInt8 = 0
        for (a, b) in zip(lhs, rhs) {
            diff |= (a ^ b)
        }
        return diff == 0
    }

    static func constantTimeEqual(_ lhs: String, _ rhs: String) -> Bool {
        constantTimeEqual(Data(lhs.utf8), Data(rhs.utf8))
    }

    static func hasControlOrInjectionChars(_ raw: String) -> Bool {
        if raw.isEmpty { return true }
        for scalar in raw.unicodeScalars {
            if scalar.value < 0x20 || scalar.value == 0x7F { return true }
            if CharacterSet.controlCharacters.contains(scalar) { return true }
        }
        return raw.contains("/") ||
            raw.contains("\\") ||
            raw.contains("?") ||
            raw.contains("#") ||
            raw.contains("@") ||
            raw.contains(" ") ||
            raw.contains("\t")
    }

    static func stripBrackets(_ raw: String) -> String {
        var h = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if h.hasPrefix("[") && h.hasSuffix("]") && h.count >= 2 {
            h = String(h.dropFirst().dropLast())
        }
        return h
    }

    static func stripIpv6Zone(_ raw: String) -> String {
        let h = stripBrackets(raw)
        if let pct = h.firstIndex(of: "%") {
            return String(h[..<pct])
        }
        return h
    }

    /// Detects non-canonical numeric IPv4 forms (`2130706433`, `0x7f000001`, `0177.0.0.1`, `127.1`)
    /// that `inet_aton` / OS resolvers can interpret as IPv4 addresses while bypassing `inet_pton`.
    static func isAmbiguousNumericIpv4Literal(_ rawHost: String) -> Bool {
        let host = stripBrackets(rawHost).trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let noTrailingDot = host.hasSuffix(".") ? String(host.dropLast()) : host
        guard !noTrailingDot.isEmpty, !noTrailingDot.contains(":") else { return false }

        let parts = noTrailingDot.split(separator: ".", omittingEmptySubsequences: false).map(String.init)
        guard (1...4).contains(parts.count), parts.allSatisfy({ !$0.isEmpty }) else { return false }

        let allNumericParts = parts.allSatisfy { part -> Bool in
            if part.hasPrefix("0x") {
                let hex = part.dropFirst(2)
                return !hex.isEmpty && hex.allSatisfy(\.isHexDigit)
            }
            return part.allSatisfy(\.isNumber)
        }
        guard allNumericParts else { return false }

        if parts.count == 4 {
            let isCanonical = parts.allSatisfy { part -> Bool in
                if part.hasPrefix("0x") { return false }
                if part.count > 1 && part.hasPrefix("0") { return false }
                guard let val = Int(part), (0...255).contains(val) else { return false }
                return true
            }
            if isCanonical { return false }
        }
        return true
    }

    static func parseCanonicalIpv4(_ rawHost: String) -> UInt32? {
        let host = stripBrackets(rawHost).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !host.isEmpty, !isAmbiguousNumericIpv4Literal(host) else { return nil }
        var addr4 = in_addr()
        guard inet_pton(AF_INET, host, &addr4) == 1 else { return nil }
        return UInt32(bigEndian: addr4.s_addr)
    }

    static func parseIpv6Bytes(_ rawHost: String) -> [UInt8]? {
        let bare = stripIpv6Zone(rawHost)
        guard !bare.isEmpty else { return nil }
        var addr6 = in6_addr()
        guard inet_pton(AF_INET6, bare, &addr6) == 1 else { return nil }
        let bytes = withUnsafeBytes(of: &addr6) { Array($0) }
        return bytes.count == 16 ? bytes : nil
    }

    static func classifyIpv4(_ ip: UInt32) -> Ipv4Classification {
        let a = (ip >> 24) & 0xFF
        let b = (ip >> 16) & 0xFF
        let c = (ip >> 8) & 0xFF
        let d = ip & 0xFF
        let isLoopback = (a == 127)
        let isLinkLocal = (a == 169 && b == 254)
        let isZeroNet = (a == 0)
        let isMulticastOrReserved = (a >= 224)
        let isCloudMetadata =
            (a == 169 && b == 254 && c == 169 && d == 254) ||
            (a == 169 && b == 254 && c == 170 && (d == 2 || d == 23)) ||
            (a == 100 && b == 100 && c == 100 && d == 200)
        let isAlibabaMetadataNet = (a == 100 && b == 100 && c == 100)
        let isIetfProtocol = (a == 192 && b == 0 && c == 0)
        let isLoopbackOrMeta = isLoopback || isLinkLocal || isZeroNet || isMulticastOrReserved || isAlibabaMetadataNet || isIetfProtocol
        let isRfc1918 = (a == 10) || (a == 172 && (16...31).contains(b)) || (a == 192 && b == 168)
        let isCgnat = (a == 100 && (64...127).contains(b))
        let isPrivate = isLoopbackOrMeta || isRfc1918 || isCgnat
        return Ipv4Classification(
            isLoopbackOrMetadata: isLoopbackOrMeta,
            isPrivateOrLan: isPrivate,
            isLoopback: isLoopback,
            isCloudMetadata: isCloudMetadata
        )
    }

    static func isLoopbackOrMetadataHost(_ rawHost: String) -> Bool {
        let trimmed = rawHost.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !hasControlOrInjectionChars(trimmed) else { return true }
        let unbracketed = stripBrackets(trimmed).lowercased()
        let bare = stripIpv6Zone(unbracketed)
        let normalized = bare.hasSuffix(".") ? String(bare.dropLast()) : bare
        guard !normalized.isEmpty else { return true }

        if normalized == "localhost" ||
            normalized == "localhost.localdomain" ||
            normalized.hasSuffix(".localhost") ||
            normalized == "0.0.0.0" ||
            normalized == "::" ||
            normalized == "::1" ||
            normalized == "metadata" ||
            normalized == "metadata.google.internal" ||
            normalized == "169.254.169.254" ||
            normalized == "169.254.170.2" ||
            normalized == "169.254.170.23" ||
            normalized == "100.100.100.200" {
            return true
        }

        if isAmbiguousNumericIpv4Literal(normalized) {
            return true
        }

        if let ip4 = parseCanonicalIpv4(normalized) {
            return classifyIpv4(ip4).isLoopbackOrMetadata
        }

        if let bytes = parseIpv6Bytes(unbracketed) {
            if let embedded = TopShelfImageUrlValidator.extractEmbeddedIpv4(fromIpv6Bytes: bytes),
               classifyIpv4(embedded).isLoopbackOrMetadata {
                return true
            }
            let isAllZero = bytes.allSatisfy { $0 == 0 }
            let isLoopback = bytes[0..<15].allSatisfy { $0 == 0 } && bytes[15] == 1
            let isLinkLocal = bytes[0] == 0xFE && (bytes[1] & 0xC0) == 0x80
            let isMulticast = bytes[0] == 0xFF
            let isDiscard = bytes[0] == 0x01 && bytes[1] == 0x00 && bytes[2..<8].allSatisfy { $0 == 0 }
            if isAllZero || isLoopback || isLinkLocal || isMulticast || isDiscard {
                return true
            }
        }
        return false
    }

    static func isPrivateOrLanHost(_ rawHost: String) -> Bool {
        let trimmed = rawHost.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !hasControlOrInjectionChars(trimmed) else { return true }
        if isLoopbackOrMetadataHost(trimmed) { return true }
        let unbracketed = stripBrackets(trimmed).lowercased()
        let bare = stripIpv6Zone(unbracketed)
        let normalized = bare.hasSuffix(".") ? String(bare.dropLast()) : bare

        if (!normalized.contains(".") && !normalized.contains(":")) ||
            normalized.hasSuffix(".local") ||
            normalized.hasSuffix(".lan") ||
            normalized.hasSuffix(".home") ||
            normalized.hasSuffix(".home.arpa") ||
            normalized.hasSuffix(".arpa") ||
            normalized.hasSuffix(".internal") ||
            normalized.hasSuffix(".localdomain") {
            return true
        }
        if let ip4 = parseCanonicalIpv4(normalized) {
            return classifyIpv4(ip4).isPrivateOrLan
        }
        if let bytes = parseIpv6Bytes(unbracketed) {
            if let embedded = TopShelfImageUrlValidator.extractEmbeddedIpv4(fromIpv6Bytes: bytes) {
                return classifyIpv4(embedded).isPrivateOrLan
            }
            let isUla = (bytes[0] & 0xFE) == 0xFC
            let isSiteLocal = bytes[0] == 0xFE && (bytes[1] & 0xC0) == 0xC0
            if isUla || isSiteLocal { return true }
        }
        return false
    }

    private static func isAllowedLanIpv4(_ ip4: UInt32, allowLoopback: Bool) -> Bool {
        let c = classifyIpv4(ip4)
        if c.isCloudMetadata { return false }
        if c.isLoopback { return allowLoopback }
        // Reject non-loopback special/metadata/link-local ranges except non-metadata RFC1918 / CGNAT (Tailscale).
        let a = (ip4 >> 24) & 0xFF
        let b = (ip4 >> 16) & 0xFF
        let cOctet = (ip4 >> 8) & 0xFF
        if a == 100 && b == 100 && cOctet == 100 { return false }
        let isRfc1918 = (a == 10) || (a == 172 && (16...31).contains(b)) || (a == 192 && b == 168)
        let isCgnat = (a == 100 && (64...127).contains(b))
        let isSafeLinkLocal = (a == 169 && b == 254 && cOctet != 169 && cOctet != 170)
        return isRfc1918 || isCgnat || isSafeLinkLocal
    }

    /// Strict LAN host validator for Companion DVR and SMB NAS connections.
    /// Rejects control/URL-injection chars, ambiguous numeric IPv4 literals, cloud metadata IPs,
    /// public IPs, and public DNS domains; allows RFC1918/CGNAT/ULA/mDNS/single-label LAN hostnames
    /// (and optionally loopback when `allowLoopback == true`).
    static func validatedLanHostForUrl(_ rawHost: String, allowLoopback: Bool = true) -> String? {
        if rawHost.unicodeScalars.contains(where: { $0.value < 0x20 || $0.value == 0x7F || CharacterSet.controlCharacters.contains($0) }) {
            return nil
        }
        let trimmed = rawHost.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !hasControlOrInjectionChars(trimmed) else { return nil }
        let clean = stripBrackets(trimmed)
        guard !clean.isEmpty, !hasControlOrInjectionChars(clean) else { return nil }
        let lower = clean.lowercased()

        if isAmbiguousNumericIpv4Literal(lower) {
            return nil
        }

        // Canonical IPv4 literal
        if let ip4 = parseCanonicalIpv4(lower) {
            return isAllowedLanIpv4(ip4, allowLoopback: allowLoopback) ? clean : nil
        }

        // IPv6 literal
        if clean.contains(":") {
            let bare = stripIpv6Zone(clean)
            guard !clean.contains("%"), let bytes = parseIpv6Bytes(bare) else { return nil }
            // Inspect embedded IPv4 (::ffff:, NAT64, 6to4, Teredo, ISATAP) BEFORE generic ULA/link-local check.
            if let embedded = TopShelfImageUrlValidator.extractEmbeddedIpv4(fromIpv6Bytes: bytes) {
                return isAllowedLanIpv4(embedded, allowLoopback: allowLoopback) ? "[\(bare)]" : nil
            }
            let isLoopback = bytes[0..<15].allSatisfy { $0 == 0 } && bytes[15] == 1
            if isLoopback {
                return allowLoopback ? "[\(bare)]" : nil
            }
            let isLinkLocal = bytes[0] == 0xFE && (bytes[1] & 0xC0) == 0x80
            let isUla = (bytes[0] & 0xFE) == 0xFC
            if isLinkLocal || isUla {
                return "[\(bare)]"
            }
            return nil
        }

        // Reject percent signs or invalid hostname characters
        guard !clean.contains("%") else { return nil }
        let noTrailingDot = lower.hasSuffix(".") ? String(lower.dropLast()) : lower
        guard !noTrailingDot.isEmpty else { return nil }

        let labels = noTrailingDot.split(separator: ".", omittingEmptySubsequences: false)
        let validLabels = labels.allSatisfy { label -> Bool in
            guard !label.isEmpty, label.count <= 63 else { return false }
            guard !label.hasPrefix("-"), !label.hasSuffix("-") else { return false }
            return label.allSatisfy { ch in
                ch.isASCII && (ch.isLetter || ch.isNumber || ch == "-")
            }
        }
        guard validLabels else { return nil }

        if noTrailingDot == "localhost" || noTrailingDot == "localhost.localdomain" {
            return allowLoopback ? clean : nil
        }
        if noTrailingDot == "metadata" || noTrailingDot == "metadata.google.internal" {
            return nil
        }

        // Single-label LAN hostname (e.g. "livingroom-pc", "synology") or local/LAN domain suffix.
        if labels.count == 1 {
            return clean
        }
        let allowedSuffixes = [
            ".local", ".lan", ".home", ".home.arpa", ".internal",
            ".localdomain", ".corp", ".ts.net", ".plex.direct"
        ]
        if allowedSuffixes.contains(where: { noTrailingDot.hasSuffix($0) }) {
            if noTrailingDot.hasSuffix(".plex.direct") {
                guard let first = labels.first else { return nil }
                let octets = first.split(separator: "-").map(String.init)
                guard octets.count == 4,
                      let ip = parseCanonicalIpv4(octets.joined(separator: ".")),
                      isAllowedLanIpv4(ip, allowLoopback: allowLoopback) else {
                    return nil
                }
            }
            return clean
        }
        return nil
    }

    static func hasUrlCredentials(_ url: URL) -> Bool {
        if url.user != nil || url.password != nil { return true }
        guard let query = url.query?.lowercased(), !query.isEmpty else { return false }
        let sensitiveQueryTokens = [
            "x-plex-token=", "api_key=", "apikey=", "token=", "access_token=",
            "auth=", "password=", "pass=", "pwd=", "secret=", "signature="
        ]
        return sensitiveQueryTokens.contains(where: { query.contains($0) })
    }

    enum UpstreamResolution {
        case approved([String])
        case blocked
        case dnsFailure
    }

    /// Resolves `host` via `getaddrinfo` (or returns the literal IP if already canonical) and filters
    /// addresses according to `allowPrivateLan`, rejecting loopback/metadata always and rejecting
    /// private LAN IPs when `allowPrivateLan == false`.
    static func resolveUpstream(
        host rawHost: String,
        allowPrivateLan: Bool,
        dohProviderId: String? = nil,
        cache: AppleDnsCache = .shared,
        dohLookup: (String, String) -> [String] = { host, providerId in
            (try? IptvHttpClient.Companion.shared.resolvePlaybackDoh(host: host, providerId: providerId)) ?? []
        }
    ) -> UpstreamResolution {
        let trimmed = rawHost.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !hasControlOrInjectionChars(trimmed) else { return .blocked }
        let bare = stripIpv6Zone(stripBrackets(trimmed))
        guard !bare.isEmpty, !isLoopbackOrMetadataHost(bare) else { return .blocked }
        if !allowPrivateLan && isPrivateOrLanHost(bare) { return .blocked }

        if parseCanonicalIpv4(bare) != nil || parseIpv6Bytes(bare) != nil {
            return .approved([bare])
        }

        let lowerBare = bare.lowercased()
        let cacheHost = lowerBare.hasSuffix(".") ? String(lowerBare.dropLast()) : lowerBare
        let provider: String? = dohProviderId.flatMap { id in
            allowPrivateLan || PublicDohPolicy.shared.shouldBypassDoh(rawHost: cacheHost) ? nil : id
        }
        if let cached = cache.get(host: cacheHost, allowPrivateLan: allowPrivateLan, dohProviderId: provider) {
            return .approved(cached)
        }
        let cacheGeneration = cache.currentGeneration()
        if let provider {
            // A failed public lookup must never leak the hostname to getaddrinfo.
            let answers = dohLookup(cacheHost, provider)
            guard !answers.isEmpty, cacheGeneration == cache.currentGeneration() else { return .dnsFailure }
            var seen = Set<String>()
            let ips = answers.filter { ip in
                !ip.contains("%") && (parseCanonicalIpv4(ip) != nil || parseIpv6Bytes(ip) != nil)
                    && !isPrivateOrLanHost(ip) && seen.insert(ip).inserted
            }
            guard !ips.isEmpty else { return .blocked }
            cache.set(host: cacheHost, allowPrivateLan: false, ips: ips,
                      expectedGeneration: cacheGeneration, dohProviderId: provider)
            return .approved(ips)
        }

        guard let systemIps = systemAddresses(host: bare) else { return .dnsFailure }
        let ordered = systemIps.filter { ip in
            !isLoopbackOrMetadataHost(ip) && (allowPrivateLan || !isPrivateOrLanHost(ip))
        }
        guard !ordered.isEmpty else { return .blocked }
        cache.set(
            host: cacheHost,
            allowPrivateLan: allowPrivateLan,
            ips: ordered,
            expectedGeneration: cacheGeneration
        )
        return .approved(ordered)
    }

    enum SplitDnsZone: Equatable {
        case lan([String])
        case notLan
        case unresolved
    }

    /// Classifies a public-looking hostname by the addresses the system resolver returns for it. Only a name
    /// whose every answer is a private LAN address counts as LAN; mixed or special answers never do.
    static func splitDnsZone(
        host: String,
        systemLookup: (String) -> [String]? = { AppleNetworkAddressPolicy.systemAddresses(host: $0) }
    ) -> SplitDnsZone {
        guard let ips = systemLookup(host), !ips.isEmpty else { return .unresolved }
        let allPrivate = ips.allSatisfy { !isLoopbackOrMetadataHost($0) && isPrivateOrLanHost($0) }
        return allPrivate ? .lan(ips) : .notLan
    }

    /// Blocks a resolution that contains a private address outside `pinnedIps`, so a later DNS answer
    /// cannot move an approved name to another LAN host. An empty set means the route carries no pin.
    static func enforcingPinnedLanAddresses(
        _ resolution: UpstreamResolution,
        pinnedIps: Set<String>
    ) -> UpstreamResolution {
        guard !pinnedIps.isEmpty, case .approved(let ips) = resolution else { return resolution }
        let hasUnpinned = ips.contains { isPrivateOrLanHost($0) && !pinnedIps.contains($0.lowercased()) }
        return hasUnpinned ? .blocked : resolution
    }

    /// Numeric addresses from `getaddrinfo`, IPv4 first and unfiltered, or `nil` when the lookup fails.
    static func systemAddresses(host: String) -> [String]? {
        var hints = addrinfo()
        hints.ai_family = AF_UNSPEC
        hints.ai_socktype = SOCK_STREAM
        var resPtr: UnsafeMutablePointer<addrinfo>?
        let rc = getaddrinfo(host, nil, &hints, &resPtr)
        guard rc == 0, let first = resPtr else { return nil }
        defer { freeaddrinfo(first) }

        var ipv4List: [String] = []
        var ipv6List: [String] = []
        var seen = Set<String>()
        var cursor: UnsafeMutablePointer<addrinfo>? = first
        while let current = cursor {
            defer { cursor = current.pointee.ai_next }
            guard let sa = current.pointee.ai_addr else { continue }
            var hostBuf = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            let gni = getnameinfo(
                sa,
                socklen_t(current.pointee.ai_addrlen),
                &hostBuf,
                socklen_t(hostBuf.count),
                nil,
                0,
                NI_NUMERICHOST
            )
            guard gni == 0 else { continue }
            let ipLiteral = stripIpv6Zone(String(cString: hostBuf))
            guard !ipLiteral.isEmpty else { continue }
            if seen.insert(ipLiteral).inserted {
                if current.pointee.ai_family == AF_INET {
                    ipv4List.append(ipLiteral)
                } else if current.pointee.ai_family == AF_INET6 {
                    ipv6List.append(ipLiteral)
                }
            }
        }
        return ipv4List + ipv6List
    }
}

/// Redirect decision shared by the pinned fetcher and the playback proxy, enforcing:
/// - `http`/`https` scheme allowlist (blocks `file://`, `data:`, etc.)
/// - HTTPS -> HTTP downgrade blocking
/// - Loopback / cloud metadata SSRF blocking (including IPv4-mapped IPv6, NAT64, ISATAP, zone IDs, decimal/hex IPv4)
/// - Multi-hop LAN zone isolation (`public -> LAN` and `LAN -> public -> LAN` blocked)
/// - Multi-hop origin-scoped credential stripping (`Authorization`, `X-Plex-Token`, `X-Emby-Token`,
///   `Cookie`, and custom headers are stripped once a redirect leaves the initial origin and never re-attached).
enum OriginScopedRedirectDelegate {
    struct RedirectEvaluation {
        let request: URLRequest?
        let nextSameOrigin: Bool
        let nextLeftLanZone: Bool
    }

    private static func lanPortKey(_ port: Int) -> Int {
        (port == 80 || port == 443) ? 0 : port
    }

    static func evaluateRedirect(
        from currentUrl: URL?,
        initialOrigin: AppleStreamSecurity.NormalizedOrigin?,
        initialTargetIsLan: Bool,
        initialHostIsSplitDnsLan: Bool = false,
        stillSameOrigin: Bool,
        leftLanZone: Bool,
        newRequest redirectedRequest: URLRequest,
        customAuthHeaderNames: Set<String> = [],
        blockHttpsDowngrade: Bool = true
    ) -> RedirectEvaluation {
        guard let targetUrl = redirectedRequest.url,
              let targetScheme = targetUrl.scheme?.lowercased(),
              targetScheme == "http" || targetScheme == "https" else {
            return RedirectEvaluation(request: nil, nextSameOrigin: false, nextLeftLanZone: true)
        }

        // Never follow redirects containing embedded userinfo credentials.
        if targetUrl.user != nil || targetUrl.password != nil {
            return RedirectEvaluation(request: nil, nextSameOrigin: false, nextLeftLanZone: true)
        }

        // Block HTTPS -> HTTP downgrade when enabled or whenever URL-level credentials are present.
        let currentIsHttps = currentUrl?.scheme?.lowercased() == "https"
        let initialIsHttps = initialOrigin?.scheme == "https"
        if (currentIsHttps || initialIsHttps) && targetScheme == "http" {
            let urlHasCreds = AppleNetworkAddressPolicy.hasUrlCredentials(targetUrl) ||
                (currentUrl.map(AppleNetworkAddressPolicy.hasUrlCredentials) ?? false)
            if blockHttpsDowngrade || urlHasCreds {
                return RedirectEvaluation(request: nil, nextSameOrigin: false, nextLeftLanZone: true)
            }
        }

        let targetHost = targetUrl.host ?? ""
        if AppleNetworkAddressPolicy.isLoopbackOrMetadataHost(targetHost) {
            return RedirectEvaluation(request: nil, nextSameOrigin: false, nextLeftLanZone: true)
        }

        let targetOrigin = AppleStreamSecurity.NormalizedOrigin(url: targetUrl)
        // A split-DNS name looks public, so only its resolved zone says that the initial host is on the LAN.
        let targetIsSplitDnsLan = initialHostIsSplitDnsLan
            && initialOrigin != nil && targetOrigin?.host == initialOrigin?.host
        let targetIsLan = AppleStreamSecurity.isPrivateOrLanHostOrTunnel(targetHost) || targetIsSplitDnsLan
        // Block public -> LAN pivot AND LAN -> public -> LAN re-entry.
        if !initialTargetIsLan && targetIsLan {
            return RedirectEvaluation(request: nil, nextSameOrigin: false, nextLeftLanZone: true)
        }
        if initialTargetIsLan && leftLanZone && targetIsLan {
            return RedirectEvaluation(request: nil, nextSameOrigin: false, nextLeftLanZone: true)
        }
        // Pin LAN redirects strictly to the initial LAN host + portKey so one LAN target
        // cannot pivot to another RFC1918 / LAN host or service port.
        if initialTargetIsLan && targetIsLan,
           let initialOrigin, let targetOrigin {
            let sameLanEndpoint = (initialOrigin.host == targetOrigin.host)
                && (lanPortKey(initialOrigin.port) == lanPortKey(targetOrigin.port))
            if !sameLanEndpoint {
                return RedirectEvaluation(request: nil, nextSameOrigin: false, nextLeftLanZone: true)
            }
        }
        let nextLeftLanZone = leftLanZone || (initialTargetIsLan && !targetIsLan)

        let nextSameOrigin = stillSameOrigin && (initialOrigin != nil) && (targetOrigin == initialOrigin)
        if nextSameOrigin {
            return RedirectEvaluation(
                request: redirectedRequest,
                nextSameOrigin: true,
                nextLeftLanZone: nextLeftLanZone
            )
        }

        var cleaned = redirectedRequest
        if let existingFields = cleaned.allHTTPHeaderFields {
            for key in existingFields.keys where AppleStreamSecurity.isAuthOrCustomSensitiveHeader(
                key,
                customAuthHeaderNames: customAuthHeaderNames
            ) {
                cleaned.setValue(nil, forHTTPHeaderField: key)
            }
        }
        for authHeader in AppleStreamSecurity.standardAuthHeaders {
            cleaned.setValue(nil, forHTTPHeaderField: authHeader)
        }
        for customHeader in customAuthHeaderNames {
            cleaned.setValue(nil, forHTTPHeaderField: customHeader)
        }
        return RedirectEvaluation(
            request: cleaned,
            nextSameOrigin: false,
            nextLeftLanZone: nextLeftLanZone
        )
    }
}

/// Single-resolution IP-pinned HTTP(S) fetcher backed by `ApplePinnedHttpProvider` and manual
/// hop-by-hop redirect validation (`OriginScopedRedirectDelegate.evaluateRedirect`) so neither
/// initial requests nor redirect hops perform unpinned `URLSession` DNS lookups (preventing
/// TTL=0 DNS rebinding TOCTOU).
enum ApplePinnedHttpFetcher {
    private static func lanPortKey(_ port: Int) -> Int {
        (port == 80 || port == 443) ? 0 : port
    }

    fileprivate final class PooledFetchSessionDelegate: NSObject, URLSessionDataDelegate, @unchecked Sendable {
        private final class CancelBox: @unchecked Sendable {
            private let lock = NSLock()
            private var cancelled = false
            private var task: URLSessionDataTask?

            func attach(_ task: URLSessionDataTask) -> Bool {
                lock.lock()
                if cancelled {
                    lock.unlock()
                    return false
                }
                self.task = task
                lock.unlock()
                return true
            }

            func cancel() {
                lock.lock()
                cancelled = true
                let activeTask = task
                task = nil
                lock.unlock()
                activeTask?.cancel()
            }
        }

        private final class TaskState {
            let maxBytes: Int
            let task: URLSessionDataTask
            var response: HTTPURLResponse?
            var buffer = Data()
            var overflowed = false
            var continuation: CheckedContinuation<(Data?, HTTPURLResponse?), Never>?

            init(
                maxBytes: Int,
                task: URLSessionDataTask,
                continuation: CheckedContinuation<(Data?, HTTPURLResponse?), Never>
            ) {
                self.maxBytes = maxBytes
                self.task = task
                self.continuation = continuation
            }
        }

        private let lock = NSLock()
        private var states: [Int: TaskState] = [:]
        private var invalidated = false

        var isInvalidated: Bool {
            lock.lock()
            defer { lock.unlock() }
            return invalidated
        }

        func run(
            session: URLSession,
            request: URLRequest,
            maxBytes: Int
        ) async -> (Data?, HTTPURLResponse?) {
            if Task.isCancelled {
                return (nil, nil)
            }
            let cancelBox = CancelBox()
            return await withTaskCancellationHandler {
                await withCheckedContinuation { (continuation: CheckedContinuation<(Data?, HTTPURLResponse?), Never>) in
                    lock.lock()
                    if invalidated || Task.isCancelled {
                        lock.unlock()
                        continuation.resume(returning: (nil, nil))
                        return
                    }
                    let task = session.dataTask(with: request)
                    let taskId = task.taskIdentifier
                    states[taskId] = TaskState(maxBytes: maxBytes, task: task, continuation: continuation)
                    guard cancelBox.attach(task) else {
                        states.removeValue(forKey: taskId)
                        lock.unlock()
                        task.cancel()
                        continuation.resume(returning: (nil, nil))
                        return
                    }
                    lock.unlock()
                    task.resume()
                }
            } onCancel: {
                cancelBox.cancel()
            }
        }

        func cancelAllTasks() {
            lock.lock()
            invalidated = true
            let activeTasks = states.values.map(\.task)
            lock.unlock()
            activeTasks.forEach { $0.cancel() }
        }

        func urlSession(
            _ session: URLSession,
            task: URLSessionTask,
            willPerformHTTPRedirection response: HTTPURLResponse,
            newRequest request: URLRequest,
            completionHandler: @escaping (URLRequest?) -> Void
        ) {
            completionHandler(nil)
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
            lock.lock()
            guard let state = states[dataTask.taskIdentifier] else {
                lock.unlock()
                completionHandler(.cancel)
                return
            }
            state.response = http
            if [301, 302, 303, 307, 308].contains(http.statusCode) {
                let cont = state.continuation
                state.continuation = nil
                states.removeValue(forKey: dataTask.taskIdentifier)
                lock.unlock()
                completionHandler(.cancel)
                cont?.resume(returning: (nil, http))
                return
            }
            if !(200...299).contains(http.statusCode) || http.expectedContentLength > Int64(state.maxBytes) {
                state.overflowed = true
                lock.unlock()
                completionHandler(.cancel)
                return
            }
            if http.expectedContentLength > 0 {
                state.buffer.reserveCapacity(Int(min(http.expectedContentLength, 262_144)))
            }
            lock.unlock()
            completionHandler(.allow)
        }

        func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
            lock.lock()
            guard let state = states[dataTask.taskIdentifier] else {
                lock.unlock()
                dataTask.cancel()
                return
            }
            if state.buffer.count + data.count > state.maxBytes {
                state.overflowed = true
                state.buffer.removeAll(keepingCapacity: false)
                lock.unlock()
                dataTask.cancel()
                return
            }
            state.buffer.append(data)
            lock.unlock()
        }

        func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
            lock.lock()
            let state = states.removeValue(forKey: task.taskIdentifier)
            let cont = state?.continuation
            state?.continuation = nil
            let overflowed = state?.overflowed ?? true
            let response = state?.response ?? (task.response as? HTTPURLResponse)
            let data = state?.buffer
            lock.unlock()
            guard let cont else { return }
            if error != nil || overflowed || (data?.isEmpty ?? true) {
                cont.resume(returning: (nil, response))
            } else {
                cont.resume(returning: (data, response))
            }
        }

        func urlSession(_ session: URLSession, didBecomeInvalidWithError error: Error?) {
            _ = error
            lock.lock()
            invalidated = true
            let orphaned = states.values.compactMap { state -> (CheckedContinuation<(Data?, HTTPURLResponse?), Never>, HTTPURLResponse?)? in
                guard let cont = state.continuation else { return nil }
                state.continuation = nil
                return (cont, state.response)
            }
            states.removeAll()
            lock.unlock()
            for (cont, response) in orphaned {
                cont.resume(returning: (nil, response))
            }
        }
    }

    fileprivate final class PinnedFetchSessionPool: @unchecked Sendable {
        static let shared = PinnedFetchSessionPool()

        fileprivate struct Key: Hashable {
            let providerId: ObjectIdentifier
            let host: String
            let port: Int32
            let ips: [String]
            let timeoutDeciSec: Int
        }

        fileprivate final class Entry: @unchecked Sendable {
            let key: Key
            let route: ApplePinnedHttpRoute
            let session: URLSession
            let delegate: PooledFetchSessionDelegate
            var activeLeases: Int = 0
            var lastUsedUptime: TimeInterval
            var lastUsedSeq: UInt64
            var retired: Bool
            var cancelOnRetire: Bool = false

            init(
                key: Key,
                route: ApplePinnedHttpRoute,
                session: URLSession,
                delegate: PooledFetchSessionDelegate,
                lastUsedUptime: TimeInterval,
                lastUsedSeq: UInt64,
                retired: Bool
            ) {
                self.key = key
                self.route = route
                self.session = session
                self.delegate = delegate
                self.lastUsedUptime = lastUsedUptime
                self.lastUsedSeq = lastUsedSeq
                self.retired = retired
            }
        }

        fileprivate final class Lease: @unchecked Sendable {
            private let pool: PinnedFetchSessionPool?
            private let entry: Entry
            private let lock = NSLock()
            private var released = false

            var session: URLSession { entry.session }
            var delegate: PooledFetchSessionDelegate { entry.delegate }

            init(pool: PinnedFetchSessionPool?, entry: Entry) {
                self.pool = pool
                self.entry = entry
            }

            deinit {
                release()
            }

            func release() {
                lock.lock()
                guard !released else {
                    lock.unlock()
                    return
                }
                released = true
                lock.unlock()
                if let pool {
                    pool.releaseLease(entry)
                } else {
                    entry.session.invalidateAndCancel()
                    entry.route.close()
                }
            }
        }

        private static let maxEntries = 16
        private static let idleTtlSeconds: TimeInterval = 60.0

        private let lock = NSLock()
        private let evictionQueue = DispatchQueue(label: "com.dialbird.fetch.pool.evict", qos: .utility)
        private var entries: [Key: Entry] = [:]
        private var generation: UInt64 = 0
        private var nextSeq: UInt64 = 0
        private var pathObserverToken: UUID?
        private var evictionWorkItem: DispatchWorkItem?

        private init() {
            pathObserverToken = AppleNetworkPathObserver.shared.addObserver { [weak self] in
                self?.invalidateAll()
            }
        }

        deinit {
            if let pathObserverToken {
                AppleNetworkPathObserver.shared.removeObserver(pathObserverToken)
            }
            invalidateAll()
        }

        func acquire(
            provider: ApplePinnedHttpProvider,
            host: String,
            port: Int32,
            approvedIps: [String],
            timeoutInterval: TimeInterval
        ) -> Lease? {
            let now = ProcessInfo.processInfo.systemUptime
            let isDefaultProvider = (provider === ApplePinnedHttpProvider.shared)
            let effectiveTimeout = (timeoutInterval.isFinite && timeoutInterval > 0)
                ? min(timeoutInterval, 3600.0)
                : 12.0
            let key = Key(
                providerId: ObjectIdentifier(provider),
                host: host.lowercased(),
                port: port,
                ips: approvedIps,
                timeoutDeciSec: Int((effectiveTimeout * 10.0).rounded())
            )

            var evicted: [Entry] = []
            var expectedGen: UInt64 = 0
            if isDefaultProvider {
                lock.lock()
                pruneIdleLocked(nowUptime: now, into: &evicted)
                if let hit = entries[key], !hit.retired, !hit.delegate.isInvalidated {
                    hit.activeLeases += 1
                    nextSeq &+= 1
                    hit.lastUsedUptime = now
                    hit.lastUsedSeq = nextSeq
                    lock.unlock()
                    evicted.forEach {
                        $0.session.finishTasksAndInvalidate()
                        $0.route.close()
                    }
                    return Lease(pool: self, entry: hit)
                }
                expectedGen = generation
                lock.unlock()
            }
            evicted.forEach {
                $0.session.finishTasksAndInvalidate()
                $0.route.close()
            }

            guard let route = provider.createRoute(
                host: host,
                port: port,
                approvedAddressLiterals: approvedIps
            ) else {
                return nil
            }
            let cfg = URLSessionConfiguration.ephemeral
            cfg.urlCache = nil
            cfg.httpCookieStorage = nil
            cfg.httpShouldSetCookies = false
            cfg.urlCredentialStorage = nil
            cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
            cfg.timeoutIntervalForRequest = effectiveTimeout
            cfg.timeoutIntervalForResource = max(effectiveTimeout, 24)
            cfg.httpMaximumConnectionsPerHost = 6
            guard route.configure(configuration: cfg) else {
                route.close()
                return nil
            }
            let delegate = PooledFetchSessionDelegate()
            let session = URLSession(configuration: cfg, delegate: delegate, delegateQueue: nil)
            let createdNow = ProcessInfo.processInfo.systemUptime
            let newEntry = Entry(
                key: key,
                route: route,
                session: session,
                delegate: delegate,
                lastUsedUptime: createdNow,
                lastUsedSeq: 0,
                retired: !isDefaultProvider
            )

            guard isDefaultProvider else {
                return Lease(pool: nil, entry: newEntry)
            }

            var toRelease: [Entry] = []
            lock.lock()
            if generation != expectedGen {
                newEntry.retired = true
                newEntry.cancelOnRetire = true
                newEntry.activeLeases = 1
                lock.unlock()
                return Lease(pool: self, entry: newEntry)
            }
            if let existing = entries[key], !existing.retired, !existing.delegate.isInvalidated {
                existing.activeLeases += 1
                nextSeq &+= 1
                existing.lastUsedUptime = createdNow
                existing.lastUsedSeq = nextSeq
                lock.unlock()
                session.invalidateAndCancel()
                route.close()
                return Lease(pool: self, entry: existing)
            }
            if let displaced = entries.removeValue(forKey: key) {
                displaced.retired = true
                if displaced.activeLeases == 0 {
                    toRelease.append(displaced)
                }
            }
            pruneIdleLocked(nowUptime: createdNow, into: &toRelease)
            while entries.count >= Self.maxEntries {
                if let victimKey = entries.min(by: { lhs, rhs in
                    let lhsIdle = (lhs.value.activeLeases == 0)
                    let rhsIdle = (rhs.value.activeLeases == 0)
                    if lhsIdle != rhsIdle { return lhsIdle }
                    return lhs.value.lastUsedSeq < rhs.value.lastUsedSeq
                })?.key, let removed = entries.removeValue(forKey: victimKey) {
                    removed.retired = true
                    if removed.activeLeases == 0 {
                        toRelease.append(removed)
                    }
                } else {
                    break
                }
            }
            nextSeq &+= 1
            newEntry.activeLeases = 1
            newEntry.lastUsedUptime = createdNow
            newEntry.lastUsedSeq = nextSeq
            entries[key] = newEntry
            scheduleIdleEvictionLocked()
            lock.unlock()
            toRelease.forEach {
                $0.session.finishTasksAndInvalidate()
                $0.route.close()
            }
            return Lease(pool: self, entry: newEntry)
        }

        fileprivate func releaseLease(_ entry: Entry) {
            let now = ProcessInfo.processInfo.systemUptime
            var toFinish: [Entry] = []
            var toCancel: [Entry] = []
            lock.lock()
            entry.activeLeases = max(0, entry.activeLeases - 1)
            nextSeq &+= 1
            entry.lastUsedUptime = now
            entry.lastUsedSeq = nextSeq
            if entry.activeLeases == 0 && (entry.retired || entry.delegate.isInvalidated) {
                if entries[entry.key] === entry {
                    entries.removeValue(forKey: entry.key)
                }
                if entry.cancelOnRetire {
                    toCancel.append(entry)
                } else {
                    toFinish.append(entry)
                }
            }
            pruneIdleLocked(nowUptime: now, into: &toFinish)
            if !entries.isEmpty {
                scheduleIdleEvictionLocked()
            }
            lock.unlock()
            toFinish.forEach {
                $0.session.finishTasksAndInvalidate()
                $0.route.close()
            }
            toCancel.forEach {
                $0.session.invalidateAndCancel()
                $0.route.close()
            }
        }

        func invalidateAll() {
            var toCloseNow: [Entry] = []
            var activeDelegates: [PooledFetchSessionDelegate] = []
            lock.lock()
            generation &+= 1
            for entry in entries.values {
                entry.retired = true
                entry.cancelOnRetire = true
                if entry.activeLeases == 0 {
                    toCloseNow.append(entry)
                } else {
                    activeDelegates.append(entry.delegate)
                }
            }
            entries.removeAll()
            evictionWorkItem?.cancel()
            evictionWorkItem = nil
            lock.unlock()
            activeDelegates.forEach { $0.cancelAllTasks() }
            toCloseNow.forEach {
                $0.session.invalidateAndCancel()
                $0.route.close()
            }
        }

        /// Caller must hold `lock`.
        private func pruneIdleLocked(nowUptime: TimeInterval, into toClose: inout [Entry]) {
            guard !entries.isEmpty else { return }
            var expiredKeys: [Key] = []
            for (k, v) in entries where v.activeLeases == 0 {
                if v.retired || v.delegate.isInvalidated || (nowUptime - v.lastUsedUptime) > Self.idleTtlSeconds {
                    expiredKeys.append(k)
                }
            }
            for k in expiredKeys {
                if let removed = entries.removeValue(forKey: k) {
                    removed.retired = true
                    toClose.append(removed)
                }
            }
        }

        /// Caller must hold `lock`. Coalesces periodic eviction so idle pooled listeners/sessions
        /// are closed even when no further `acquire()` calls arrive.
        private func scheduleIdleEvictionLocked() {
            guard evictionWorkItem == nil, !entries.isEmpty else { return }
            let work = DispatchWorkItem { [weak self] in
                self?.runScheduledIdleEviction()
            }
            evictionWorkItem = work
            evictionQueue.asyncAfter(deadline: .now() + Self.idleTtlSeconds, execute: work)
        }

        private func runScheduledIdleEviction() {
            let now = ProcessInfo.processInfo.systemUptime
            var toClose: [Entry] = []
            lock.lock()
            evictionWorkItem = nil
            pruneIdleLocked(nowUptime: now, into: &toClose)
            if !entries.isEmpty {
                scheduleIdleEvictionLocked()
            }
            lock.unlock()
            toClose.forEach {
                $0.session.finishTasksAndInvalidate()
                $0.route.close()
            }
        }
    }

    static func defaultResolveUpstream(
        host: String,
        allowPrivateLan: Bool
    ) -> AppleNetworkAddressPolicy.UpstreamResolution {
        let dohProviderId: String? = (!allowPrivateLan && IptvHttpClient.Companion.shared.isDohEnabled())
            ? IptvHttpClient.Companion.shared.currentDohProvider().id
            : nil
        return AppleNetworkAddressPolicy.resolveUpstream(
            host: host,
            allowPrivateLan: allowPrivateLan,
            dohProviderId: dohProviderId
        )
    }

    static func fetch(
        request initialRequest: URLRequest,
        allowPrivateLan: Bool,
        maxBytes: Int,
        timeoutInterval: TimeInterval = 12,
        maxRedirects: Int = 10,
        customAuthHeaderNames: Set<String> = [],
        provider: ApplePinnedHttpProvider = .shared,
        resolveUpstream: @escaping @Sendable (String, Bool) -> AppleNetworkAddressPolicy.UpstreamResolution = { host, allowLan in
            ApplePinnedHttpFetcher.defaultResolveUpstream(host: host, allowPrivateLan: allowLan)
        }
    ) async -> (data: Data, response: HTTPURLResponse)? {
        guard maxBytes > 0,
              let initialUrl = initialRequest.url,
              initialUrl.user == nil,
              initialUrl.password == nil,
              let initialOrigin = AppleStreamSecurity.NormalizedOrigin(url: initialUrl),
              !AppleNetworkAddressPolicy.isLoopbackOrMetadataHost(initialOrigin.host) else {
            return nil
        }
        let initialIsLanHost = AppleStreamSecurity.isPrivateOrLanHostOrTunnel(initialOrigin.host)
        if !allowPrivateLan && initialIsLanHost {
            return nil
        }

        var effectiveInitialTargetIsLan: Bool? = nil
        var initialHostIsSplitDnsLan = false
        var pinnedLanIps: Set<String> = []
        var stillSameOrigin = true
        var leftLanZone = false
        var currentRequest = initialRequest
        var redirectCount = 0

        while !Task.isCancelled {
            guard let hopUrl = currentRequest.url,
                  hopUrl.user == nil,
                  hopUrl.password == nil,
                  let hopOrigin = AppleStreamSecurity.NormalizedOrigin(url: hopUrl),
                  !AppleNetworkAddressPolicy.isLoopbackOrMetadataHost(hopOrigin.host) else {
                return nil
            }
            let allowPrivateForHop = allowPrivateLan && !leftLanZone
            let rawResolution = await Task.detached(priority: .utility) {
                resolveUpstream(hopOrigin.host, allowPrivateForHop)
            }.value
            let resolution = AppleNetworkAddressPolicy.enforcingPinnedLanAddresses(
                rawResolution,
                pinnedIps: pinnedLanIps
            )
            guard !Task.isCancelled, case .approved(let resolvedIps) = resolution else {
                return nil
            }
            let safeIps = resolvedIps.filter { ip in
                let bare = AppleNetworkAddressPolicy.stripIpv6Zone(AppleNetworkAddressPolicy.stripBrackets(ip))
                guard !bare.isEmpty,
                      !AppleNetworkAddressPolicy.isLoopbackOrMetadataHost(bare),
                      (AppleNetworkAddressPolicy.parseCanonicalIpv4(bare) != nil
                          || AppleNetworkAddressPolicy.parseIpv6Bytes(bare) != nil) else {
                    return false
                }
                if !allowPrivateForHop && AppleNetworkAddressPolicy.isPrivateOrLanHost(bare) {
                    return false
                }
                return true
            }
            guard !safeIps.isEmpty else { return nil }

            let approvedIps: [String]
            if let expectedPlexIp = ApplePlexSmbPathHelper.extractPlexDirectIpv4(fromHost: hopOrigin.host) {
                let matched = safeIps.filter { $0 == expectedPlexIp }
                guard !matched.isEmpty else { return nil }
                approvedIps = matched
            } else {
                approvedIps = safeIps
            }

            let resolvedIsPrivate = approvedIps.contains(where: { AppleNetworkAddressPolicy.isPrivateOrLanHost($0) })
            let hopIsLan = resolvedIsPrivate || AppleStreamSecurity.isPrivateOrLanHostOrTunnel(hopOrigin.host)
            if redirectCount == 0 {
                if resolvedIsPrivate && !allowPrivateLan {
                    return nil
                }
                effectiveInitialTargetIsLan = allowPrivateLan && (initialIsLanHost || resolvedIsPrivate)
                initialHostIsSplitDnsLan = allowPrivateLan && !initialIsLanHost && resolvedIsPrivate
                if resolvedIsPrivate {
                    pinnedLanIps = Set(
                        approvedIps
                            .filter { AppleNetworkAddressPolicy.isPrivateOrLanHost($0) }
                            .map { $0.lowercased() }
                    )
                }
            } else {
                let initialIsLan = effectiveInitialTargetIsLan ?? false
                if hopIsLan {
                    guard allowPrivateForHop, initialIsLan, !leftLanZone else { return nil }
                    let sameLanEndpoint = (hopOrigin.host == initialOrigin.host)
                        && (lanPortKey(hopOrigin.port) == lanPortKey(initialOrigin.port))
                    guard sameLanEndpoint else { return nil }
                }
            }

            let routeHost = AppleNetworkAddressPolicy.stripBrackets(hopOrigin.host)
            guard let lease = PinnedFetchSessionPool.shared.acquire(
                provider: provider,
                host: routeHost,
                port: Int32(hopOrigin.port),
                approvedIps: Array(approvedIps.prefix(4)),
                timeoutInterval: timeoutInterval
            ) else {
                return nil
            }

            let (dataOpt, respOpt) = await lease.delegate.run(
                session: lease.session,
                request: currentRequest,
                maxBytes: maxBytes
            )
            lease.release()

            guard !Task.isCancelled, let http = respOpt else {
                return nil
            }

            if [301, 302, 303, 307, 308].contains(http.statusCode),
               let locationRaw = http.value(forHTTPHeaderField: "Location")?.trimmingCharacters(in: .whitespacesAndNewlines),
               !locationRaw.isEmpty {
                guard redirectCount < maxRedirects,
                      let nextUrl = URL(string: locationRaw, relativeTo: hopUrl)?.absoluteURL else {
                    return nil
                }
                var candidateReq = currentRequest
                candidateReq.url = nextUrl
                if http.statusCode == 303 && candidateReq.httpMethod?.uppercased() != "HEAD" {
                    candidateReq.httpMethod = "GET"
                }
                let eval = OriginScopedRedirectDelegate.evaluateRedirect(
                    from: http.url ?? hopUrl,
                    initialOrigin: initialOrigin,
                    initialTargetIsLan: effectiveInitialTargetIsLan ?? false,
                    initialHostIsSplitDnsLan: initialHostIsSplitDnsLan,
                    stillSameOrigin: stillSameOrigin,
                    leftLanZone: leftLanZone,
                    newRequest: candidateReq,
                    customAuthHeaderNames: customAuthHeaderNames,
                    blockHttpsDowngrade: true
                )
                guard let sanitizedNext = eval.request else {
                    return nil
                }
                stillSameOrigin = eval.nextSameOrigin
                leftLanZone = eval.nextLeftLanZone
                currentRequest = sanitizedNext
                redirectCount += 1
            } else if (200...299).contains(http.statusCode), let data = dataOpt {
                return (data, http)
            } else {
                return nil
            }
        }
        return nil
    }
}
