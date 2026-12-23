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
final class AppleNetworkPathObserver: @unchecked Sendable {
    static let shared = AppleNetworkPathObserver()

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

    private let lock = NSLock()
    private let queue = DispatchQueue(label: "com.dialbird.network.path-monitor", qos: .utility)
    private var monitor: NWPathMonitor?
    private var hasInitialSignature = false
    private var lastSignature: PathSignature?
    private var observers: [UUID: () -> Void] = [:]

    func addObserver(_ handler: @escaping () -> Void) -> UUID {
        let id = UUID()
        lock.lock()
        observers[id] = handler
        let shouldStart = (monitor == nil)
        if shouldStart {
            let newMonitor = NWPathMonitor()
            newMonitor.pathUpdateHandler = { [weak self] path in
                self?.handlePathUpdate(path)
            }
            monitor = newMonitor
            lock.unlock()
            newMonitor.start(queue: queue)
            return id
        }
        lock.unlock()
        return id
    }

    func removeObserver(_ id: UUID) {
        lock.lock()
        observers.removeValue(forKey: id)
        lock.unlock()
    }

    private func handlePathUpdate(_ path: NWPath) {
        let signature = PathSignature(path: path)
        var callbacks: [() -> Void] = []
        lock.lock()
        if !hasInitialSignature {
            hasInitialSignature = true
            lastSignature = signature
            lock.unlock()
            return
        }
        guard signature != lastSignature else {
            lock.unlock()
            return
        }
        lastSignature = signature
        callbacks = Array(observers.values)
        lock.unlock()
        callbacks.forEach { $0() }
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

    /// Extracts an embedded IPv4 address from IPv4-mapped (`::ffff:0:0/96`), IPv4-compatible,
    /// IPv4-translated (`::ffff:0:0:0/96`), NAT64 (`64:ff9b::/96` & `64:ff9b:1::/48`),
    /// 6to4 (`2002::/16`), Teredo (`2001:0000::/32`), or ISATAP (`*::0:5efe:a.b.c.d`) IPv6 addresses.
    static func extractEmbeddedIpv4(fromIpv6Bytes bytes: [UInt8]) -> UInt32? {
        guard bytes.count == 16 else { return nil }
        // ::ffff:a.b.c.d (IPv4-mapped)
        if bytes[0..<10].allSatisfy({ $0 == 0 }) && bytes[10] == 0xFF && bytes[11] == 0xFF {
            return packIpv4(bytes[12], bytes[13], bytes[14], bytes[15])
        }
        // ::ffff:0:a.b.c.d (IPv4-translated RFC 2765)
        if bytes[0..<8].allSatisfy({ $0 == 0 }) && bytes[8] == 0xFF && bytes[9] == 0xFF && bytes[10] == 0 && bytes[11] == 0 {
            return packIpv4(bytes[12], bytes[13], bytes[14], bytes[15])
        }
        // ::a.b.c.d (deprecated IPv4-compatible, excluding :: and ::1)
        if bytes[0..<12].allSatisfy({ $0 == 0 }) {
            let tail = packIpv4(bytes[12], bytes[13], bytes[14], bytes[15])
            if tail > 1 { return tail }
        }
        // 64:ff9b::/96 (NAT64 well-known prefix RFC 6052)
        if bytes[0] == 0x00 && bytes[1] == 0x64 && bytes[2] == 0xFF && bytes[3] == 0x9B &&
            bytes[4..<12].allSatisfy({ $0 == 0 }) {
            return packIpv4(bytes[12], bytes[13], bytes[14], bytes[15])
        }
        // 64:ff9b:1::/48 (NAT64 local-use prefix RFC 8215)
        if bytes[0] == 0x00 && bytes[1] == 0x64 && bytes[2] == 0xFF && bytes[3] == 0x9B &&
            bytes[4] == 0x00 && bytes[5] == 0x01 {
            return packIpv4(bytes[12], bytes[13], bytes[14], bytes[15])
        }
        // 2002::/16 (6to4)
        if bytes[0] == 0x20 && bytes[1] == 0x02 {
            return packIpv4(bytes[2], bytes[3], bytes[4], bytes[5])
        }
        // 2001:0000::/32 (Teredo: last 4 bytes XOR 0xFF)
        if bytes[0] == 0x20 && bytes[1] == 0x01 && bytes[2] == 0x00 && bytes[3] == 0x00 {
            return packIpv4(bytes[12] ^ 0xFF, bytes[13] ^ 0xFF, bytes[14] ^ 0xFF, bytes[15] ^ 0xFF)
        }
        // ISATAP (RFC 5214): interface identifier 0000:5efe / 0200:5efe / 0300:5efe
        if (bytes[8] & 0xFC) == 0 && bytes[9] == 0x00 && bytes[10] == 0x5E && bytes[11] == 0xFE {
            return packIpv4(bytes[12], bytes[13], bytes[14], bytes[15])
        }
        return nil
    }

    private static func packIpv4(_ a: UInt8, _ b: UInt8, _ c: UInt8, _ d: UInt8) -> UInt32 {
        (UInt32(a) << 24) | (UInt32(b) << 16) | (UInt32(c) << 8) | UInt32(d)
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
            if let embedded = extractEmbeddedIpv4(fromIpv6Bytes: bytes),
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
            if let embedded = extractEmbeddedIpv4(fromIpv6Bytes: bytes) {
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
            if let embedded = extractEmbeddedIpv4(fromIpv6Bytes: bytes) {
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

    /// Resolves `host` via `getaddrinfo` (or returns the literal IP if already canonical) and filters
    /// addresses according to `allowPrivateLan`, rejecting loopback/metadata always and rejecting
    /// private LAN IPs when `allowPrivateLan == false`.
    static func resolveAndValidateUpstreamIPs(
        host: String,
        allowPrivateLan: Bool,
        cache: AppleDnsCache = .shared
    ) -> [String]? {
        guard case .approved(let ips) = resolveUpstream(
            host: host,
            allowPrivateLan: allowPrivateLan,
            cache: cache
        ) else { return nil }
        return ips
    }

    enum UpstreamResolution {
        case approved([String])
        case blocked
        case dnsFailure
    }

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

/// Shared `URLSessionTaskDelegate` enforcing:
/// - `http`/`https` scheme allowlist (blocks `file://`, `data:`, etc.)
/// - HTTPS -> HTTP downgrade blocking
/// - Loopback / cloud metadata SSRF blocking (including IPv4-mapped IPv6, NAT64, ISATAP, zone IDs, decimal/hex IPv4)
/// - Multi-hop LAN zone isolation (`public -> LAN` and `LAN -> public -> LAN` blocked)
/// - Multi-hop origin-scoped credential stripping (`Authorization`, `X-Plex-Token`, `X-Emby-Token`,
///   `Cookie`, and custom headers are stripped once a redirect leaves the initial origin and never re-attached).
final class OriginScopedRedirectDelegate: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    static let shared = OriginScopedRedirectDelegate()

    struct RedirectEvaluation {
        let request: URLRequest?
        let nextSameOrigin: Bool
        let nextLeftLanZone: Bool
    }

    private struct HopState {
        let initialOrigin: AppleStreamSecurity.NormalizedOrigin?
        let initialTargetIsLan: Bool
        var stillSameOrigin: Bool
        var leftLanZone: Bool
        var redirectCount: Int
    }

    private let customAuthHeaderNames: Set<String>
    private let allowRedirects: Bool
    private let maxRedirects: Int
    private let blockHttpsDowngrade: Bool
    private let validateResolvedDns: Bool
    private let explicitInitialTargetIsLan: Bool?
    private let lock = NSLock()
    private final class TaskState {
        weak var task: URLSessionTask?
        let state: HopState
        init(_ task: URLSessionTask, state: HopState) {
            self.task = task
            self.state = state
        }
    }
    private var hopStates: [ObjectIdentifier: TaskState] = [:]

    init(
        customAuthHeaderNames: Set<String> = [],
        allowRedirects: Bool = true,
        maxRedirects: Int = 10,
        blockHttpsDowngrade: Bool = true,
        validateResolvedDns: Bool = true,
        explicitInitialTargetIsLan: Bool? = nil
    ) {
        self.customAuthHeaderNames = customAuthHeaderNames
        self.allowRedirects = allowRedirects
        self.maxRedirects = max(0, maxRedirects)
        self.blockHttpsDowngrade = blockHttpsDowngrade
        self.validateResolvedDns = validateResolvedDns
        self.explicitInitialTargetIsLan = explicitInitialTargetIsLan
        super.init()
    }

    static func makeEphemeralSession(
        timeoutIntervalForRequest: TimeInterval = 12,
        customAuthHeaderNames: Set<String> = [],
        allowRedirects: Bool = true,
        initialTargetIsLan: Bool? = nil
    ) -> URLSession {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.urlCache = nil
        cfg.httpCookieStorage = nil
        cfg.httpShouldSetCookies = false
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        cfg.timeoutIntervalForRequest = timeoutIntervalForRequest
        let delegate: OriginScopedRedirectDelegate
        if customAuthHeaderNames.isEmpty && allowRedirects && initialTargetIsLan == nil {
            delegate = OriginScopedRedirectDelegate.shared
        } else {
            delegate = OriginScopedRedirectDelegate(
                customAuthHeaderNames: customAuthHeaderNames,
                allowRedirects: allowRedirects,
                explicitInitialTargetIsLan: initialTargetIsLan
            )
        }
        return URLSession(configuration: cfg, delegate: delegate, delegateQueue: nil)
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

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        guard allowRedirects else {
            completionHandler(nil)
            return
        }

        let taskKey = ObjectIdentifier(task)
        lock.lock()
        var state: HopState
        if let existing = hopStates[taskKey], existing.task === task {
            state = existing.state
        } else {
            let origUrl = task.originalRequest?.url
            let origOrigin = origUrl.flatMap(AppleStreamSecurity.NormalizedOrigin.init(url:))
            let origIsLan = explicitInitialTargetIsLan
                ?? (origUrl?.host.map(AppleStreamSecurity.isPrivateOrLanHostOrTunnel) ?? false)
            state = HopState(
                initialOrigin: origOrigin,
                initialTargetIsLan: origIsLan,
                stillSameOrigin: true,
                leftLanZone: false,
                redirectCount: 0
            )
        }
        state.redirectCount += 1
        if state.redirectCount > maxRedirects {
            hopStates.removeValue(forKey: taskKey)
            lock.unlock()
            completionHandler(nil)
            return
        }
        let snapshot = state
        lock.unlock()

        let eval = Self.evaluateRedirect(
            from: response.url ?? task.currentRequest?.url ?? task.originalRequest?.url,
            initialOrigin: snapshot.initialOrigin,
            initialTargetIsLan: snapshot.initialTargetIsLan,
            stillSameOrigin: snapshot.stillSameOrigin,
            leftLanZone: snapshot.leftLanZone,
            newRequest: request,
            customAuthHeaderNames: customAuthHeaderNames,
            blockHttpsDowngrade: blockHttpsDowngrade
        )

        if validateResolvedDns,
           let sanitized = eval.request,
           let targetHost = sanitized.url?.host {
            let allowPrivateForHop = snapshot.initialTargetIsLan && !eval.nextLeftLanZone
            guard AppleNetworkAddressPolicy.resolveAndValidateUpstreamIPs(
                host: targetHost,
                allowPrivateLan: allowPrivateForHop
            ) != nil else {
                lock.lock()
                hopStates.removeValue(forKey: taskKey)
                lock.unlock()
                completionHandler(nil)
                return
            }
        }

        lock.lock()
        if eval.request != nil {
            state.stillSameOrigin = eval.nextSameOrigin
            state.leftLanZone = eval.nextLeftLanZone
            if hopStates.count > 128 { hopStates = hopStates.filter { $0.value.task != nil } }
            hopStates[taskKey] = TaskState(task, state: state)
        } else {
            hopStates.removeValue(forKey: taskKey)
        }
        lock.unlock()

        completionHandler(eval.request)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        lock.lock()
        hopStates.removeValue(forKey: ObjectIdentifier(task))
        lock.unlock()
    }
}

/// Single-resolution IP-pinned HTTP(S) fetcher backed by `ApplePinnedHttpProvider` and manual
/// hop-by-hop redirect validation (`OriginScopedRedirectDelegate.evaluateRedirect`) so neither
/// initial requests nor redirect hops perform unpinned `URLSession` DNS lookups (preventing
/// TTL=0 DNS rebinding TOCTOU).
enum ApplePinnedHttpFetcher {
    private final class RedirectBlockingDelegate: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
        static let shared = RedirectBlockingDelegate()
        func urlSession(
            _ session: URLSession,
            task: URLSessionTask,
            willPerformHTTPRedirection response: HTTPURLResponse,
            newRequest request: URLRequest,
            completionHandler: @escaping (URLRequest?) -> Void
        ) {
            completionHandler(nil)
        }
    }

    private static func lanPortKey(_ port: Int) -> Int {
        (port == 80 || port == 443) ? 0 : port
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
            AppleNetworkAddressPolicy.resolveUpstream(host: host, allowPrivateLan: allowLan)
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
            let resolution = await Task.detached(priority: .utility) {
                resolveUpstream(hopOrigin.host, allowPrivateForHop)
            }.value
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
            guard let route = provider.createRoute(
                host: routeHost,
                port: Int32(hopOrigin.port),
                approvedAddressLiterals: Array(approvedIps.prefix(4))
            ) else {
                return nil
            }

            let cfg = URLSessionConfiguration.ephemeral
            cfg.urlCache = nil
            cfg.httpCookieStorage = nil
            cfg.httpShouldSetCookies = false
            cfg.urlCredentialStorage = nil
            cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
            cfg.timeoutIntervalForRequest = timeoutInterval
            cfg.timeoutIntervalForResource = max(timeoutInterval, 24)
            guard route.configure(configuration: cfg) else {
                route.close()
                return nil
            }
            let session = URLSession(configuration: cfg, delegate: RedirectBlockingDelegate.shared, delegateQueue: nil)

            enum HopOutcome {
                case redirect(URLRequest)
                case success(Data, HTTPURLResponse)
                case stop
            }

            let outcome: HopOutcome
            do {
                let (asyncBytes, resp) = try await session.bytes(for: currentRequest)
                guard !Task.isCancelled, let http = resp as? HTTPURLResponse else {
                    asyncBytes.task.cancel()
                    session.invalidateAndCancel()
                    route.close()
                    return nil
                }

                if [301, 302, 303, 307, 308].contains(http.statusCode),
                   let locationRaw = http.value(forHTTPHeaderField: "Location")?.trimmingCharacters(in: .whitespacesAndNewlines),
                   !locationRaw.isEmpty {
                    asyncBytes.task.cancel()
                    session.invalidateAndCancel()
                    route.close()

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
                    outcome = .redirect(sanitizedNext)
                } else if (200...299).contains(http.statusCode),
                          http.expectedContentLength <= Int64(maxBytes) {
                    let taskBox = UncheckedSendable(value: asyncBytes.task)
                    let dataOpt = try await withTaskCancellationHandler {
                        var buf = Data()
                        if http.expectedContentLength > 0 {
                            buf.reserveCapacity(min(Int(http.expectedContentLength), 262_144))
                        }
                        var chunk = [UInt8]()
                        chunk.reserveCapacity(16_384)
                        for try await byte in asyncBytes {
                            if Task.isCancelled { return Data?.none }
                            chunk.append(byte)
                            if chunk.count >= 16_384 {
                                buf.append(contentsOf: chunk)
                                chunk.removeAll(keepingCapacity: true)
                                if buf.count > maxBytes { return Data?.none }
                            }
                        }
                        if !chunk.isEmpty {
                            buf.append(contentsOf: chunk)
                        }
                        if Task.isCancelled || buf.isEmpty || buf.count > maxBytes {
                            return Data?.none
                        }
                        return buf
                    } onCancel: {
                        taskBox.value.cancel()
                    }
                    asyncBytes.task.cancel()
                    session.invalidateAndCancel()
                    route.close()
                    if let data = dataOpt {
                        outcome = .success(data, http)
                    } else {
                        outcome = .stop
                    }
                } else {
                    asyncBytes.task.cancel()
                    session.invalidateAndCancel()
                    route.close()
                    outcome = .stop
                }
            } catch {
                session.invalidateAndCancel()
                route.close()
                return nil
            }

            switch outcome {
            case .redirect(let nextReq):
                currentRequest = nextReq
                redirectCount += 1
            case .success(let data, let http):
                return (data, http)
            case .stop:
                return nil
            }
        }
        return nil
    }
}
