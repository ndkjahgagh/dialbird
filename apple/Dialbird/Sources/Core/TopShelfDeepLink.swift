import Foundation
import Darwin
#if os(tvOS)
import TVServices
#endif

/// Shared App Group Top Shelf snapshot models consumed by `DialbirdTopShelf`.
struct TopShelfChannelEntry: Codable, Equatable, Sendable {
    var channelId: String
    var title: String
    var programTitle: String
    var badge: String
    var logoUrl: String? = nil
}

struct TopShelfResumeEntry: Codable, Equatable, Sendable {
    var itemKey: String
    var title: String
    var progressFraction: Double
    var artworkUrl: String? = nil
}

struct TopShelfSnapshot: Codable, Equatable, Sendable {
    static let defaultsKey = "dialbird_top_shelf_snapshot_v1"

    var parentalRestricted: Bool
    var favoriteChannels: [TopShelfChannelEntry]
    var continueWatching: [TopShelfResumeEntry]
    var updatedAtEpochSec: Int64
    var hasFavorites: Bool? = nil
    var sportsEnabled: Bool? = nil
}

/// Shared App Group Top Shelf sports entry consumed by `DialbirdTopShelf`.
struct TopShelfSportsEntry: Codable, Equatable, Sendable {
    var gameId: String
    var title: String
    var leagueLabel: String
    var statusDetail: String
    var channelId: String? = nil
    var artworkUrl: String? = nil
}

struct TopShelfSportsSnapshot: Codable, Equatable, Sendable {
    var sportsEnabled: Bool
    var parentalRestricted: Bool
    var liveGames: [TopShelfSportsEntry]
    var updatedAtEpochSec: Int64

    func expired(at now: Int64) -> Bool {
        updatedAtEpochSec <= 0 || updatedAtEpochSec > now || now - updatedAtEpochSec >= 15 * 60
    }
}

enum TopShelfSportsStore {
    static let appGroupId = "group.com.dialbird.app"
    static let sportsDefaultsKey = "dialbird_top_shelf_sports_v1"

    static func sync(
        sportsEnabled: Bool,
        parentalRestricted: Bool,
        games: [TopShelfSportsEntry],
        suiteName: String = appGroupId,
        now: Int64 = Int64(Date().timeIntervalSince1970)
    ) {
        let gatedGames = (sportsEnabled && !parentalRestricted) ? Array(games.prefix(8)) : []
        let snapshot = TopShelfSportsSnapshot(
            sportsEnabled: sportsEnabled && !parentalRestricted,
            parentalRestricted: parentalRestricted,
            liveGames: gatedGames,
            updatedAtEpochSec: now
        )
        guard let defaults = UserDefaults(suiteName: suiteName),
              let data = try? JSONEncoder().encode(snapshot) else {
            return
        }
        if let existing = defaults.data(forKey: sportsDefaultsKey),
           let prev = try? JSONDecoder().decode(TopShelfSportsSnapshot.self, from: existing),
           prev.sportsEnabled == snapshot.sportsEnabled,
           prev.parentalRestricted == snapshot.parentalRestricted,
           prev.liveGames == snapshot.liveGames,
           !prev.expired(at: now) {
            // A successful poll can leave the score unchanged.
            if prev.updatedAtEpochSec != now { defaults.set(data, forKey: sportsDefaultsKey) }
            return
        }
        defaults.set(data, forKey: sportsDefaultsKey)
        #if os(tvOS)
        TVTopShelfContentProvider.topShelfContentDidChange()
        #endif
    }

    static func load(
        from defaults: UserDefaults,
        now: Int64 = Int64(Date().timeIntervalSince1970)
    ) -> TopShelfSportsSnapshot? {
        guard let data = defaults.data(forKey: sportsDefaultsKey),
              var snapshot = try? JSONDecoder().decode(TopShelfSportsSnapshot.self, from: data) else { return nil }
        if snapshot.expired(at: now) { snapshot.liveGames = [] }
        return snapshot
    }
}

/// Deep-link URL builder shared between `Dialbird` and `DialbirdTopShelf` so
/// channel IDs containing `:` or `/` are escaped safely without truncation.
enum TopShelfDeepLink {
    private static let pathSegmentAllowed = CharacterSet.urlPathAllowed.subtracting(CharacterSet(charactersIn: "/"))

    static func channelDeepLinkUrl(channelId: String) -> URL? {
        let encoded = channelId.addingPercentEncoding(withAllowedCharacters: pathSegmentAllowed) ?? channelId
        return URL(string: "dialbird://channel/\(encoded)")
    }

    static func sportsGameDeepLinkUrl(gameId: String, channelId: String?) -> URL? {
        let cleanCh = channelId?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard !cleanCh.isEmpty else {
            return URL(string: "dialbird://home")
        }
        let encodedCh = cleanCh.addingPercentEncoding(withAllowedCharacters: pathSegmentAllowed) ?? cleanCh
        var comps = URLComponents()
        comps.scheme = "dialbird"
        comps.host = "channel"
        comps.percentEncodedPath = "/\(encodedCh)"
        if !gameId.isEmpty {
            comps.queryItems = [URLQueryItem(name: "gameId", value: gameId)]
        }
        return comps.url ?? channelDeepLinkUrl(channelId: cleanCh)
    }

    static func deepLinkUrl(forItemKey itemKey: String) -> URL? {
        let parts = itemKey.split(separator: ":", maxSplits: 1).map(String.init)
        guard parts.count == 2 else { return nil }
        let kind = parts[0]
        let payload = parts[1]
        let encodedSegment = payload.addingPercentEncoding(withAllowedCharacters: pathSegmentAllowed) ?? payload
        switch kind {
        case "recording":
            return URL(string: "dialbird://recording/\(encodedSegment)")
        case "replay":
            return URL(string: "dialbird://replay/\(encodedSegment)")
        case "catchup":
            guard let lastColon = payload.lastIndex(of: ":") else {
                return nil
            }
            let channelId = String(payload[..<lastColon])
            let startSec = String(payload[payload.index(after: lastColon)...])
            guard !channelId.isEmpty, Int64(startSec) != nil else {
                return nil
            }
            var comps = URLComponents()
            comps.scheme = "dialbird"
            comps.host = "catchup"
            comps.queryItems = [
                URLQueryItem(name: "channelId", value: channelId),
                URLQueryItem(name: "startSec", value: startSec),
            ]
            return comps.url
        case "plex":
            guard !payload.isEmpty else { return nil }
            var comps = URLComponents()
            comps.scheme = "dialbird"
            comps.host = "plex"
            if let colon = payload.firstIndex(of: ":") {
                let serverMachineId = String(payload[..<colon])
                let ratingKey = String(payload[payload.index(after: colon)...])
                guard !ratingKey.isEmpty else { return nil }
                var items = [URLQueryItem(name: "ratingKey", value: ratingKey)]
                if !serverMachineId.isEmpty {
                    items.insert(URLQueryItem(name: "serverMachineId", value: serverMachineId), at: 0)
                }
                comps.queryItems = items
            } else {
                comps.queryItems = [URLQueryItem(name: "ratingKey", value: payload)]
            }
            return comps.url
        case "jellyfin":
            guard !payload.isEmpty else { return nil }
            return URL(string: "dialbird://jellyfin/\(encodedSegment)")
        case "offline_vod":
            guard !payload.isEmpty else { return nil }
            return URL(string: "dialbird://offline_vod/\(encodedSegment)")
        case "iptv_vod", "vod":
            guard !payload.isEmpty else { return nil }
            var comps = URLComponents()
            comps.scheme = "dialbird"
            comps.host = "vod"
            comps.queryItems = [URLQueryItem(name: "key", value: itemKey)]
            return comps.url
        default:
            return nil
        }
    }
}

/// Shared Top Shelf artwork URL validator compiled into both `Dialbird` and `DialbirdTopShelf`.
/// Rejects non-HTTP(S) schemes, embedded userinfo credentials, control characters, loopback/metadata
/// hosts, and URLs carrying sensitive query tokens (`X-Plex-Token`, `api_key`, `token`, etc.).
enum TopShelfImageUrlValidator {
    private static let sensitiveQueryParamNames: Set<String> = [
        "x-plex-token",
        "api_key",
        "apikey",
        "token",
        "access_token",
        "auth",
        "password",
        "passwd",
        "secret",
    ]

    static func validatedHttpImageUrl(_ raw: String) -> URL? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
              !trimmed.unicodeScalars.contains(where: { $0.value < 0x20 || $0.value == 0x7F }),
              let comps = URLComponents(string: trimmed),
              let scheme = comps.scheme?.lowercased(),
              scheme == "https" || scheme == "http",
              comps.user == nil,
              comps.password == nil,
              let rawHost = comps.host?.trimmingCharacters(in: .whitespacesAndNewlines),
              !rawHost.isEmpty,
              let url = comps.url,
              url.user == nil,
              url.password == nil else {
            return nil
        }

        let host = rawHost.lowercased()
        let unbracketed = (host.hasPrefix("[") && host.hasSuffix("]") && host.count >= 2)
            ? String(host.dropFirst().dropLast())
            : host
        let zoneStripped = unbracketed.split(separator: "%", maxSplits: 1).first.map(String.init) ?? unbracketed
        if isDisallowedHost(zoneStripped) {
            return nil
        }
        if let queryItems = comps.queryItems {
            for item in queryItems {
                if sensitiveQueryParamNames.contains(item.name.lowercased()) {
                    return nil
                }
            }
        }
        return url
    }

    private static func isDisallowedHost(_ host: String) -> Bool {
        let trimmed = host.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !trimmed.isEmpty else { return true }
        let normalized = trimmed.hasSuffix(".") ? String(trimmed.dropLast()) : trimmed
        guard !normalized.isEmpty else { return true }

        if normalized == "localhost"
            || normalized == "localhost.localdomain"
            || normalized.hasSuffix(".localhost")
            || normalized.hasSuffix(".local")
            || normalized.hasSuffix(".lan")
            || normalized.hasSuffix(".home")
            || normalized.hasSuffix(".home.arpa")
            || normalized.hasSuffix(".arpa")
            || normalized.hasSuffix(".internal")
            || normalized.hasSuffix(".localdomain")
            || normalized == "metadata"
            || normalized == "metadata.google.internal" {
            return true
        }

        // Reject ambiguous non-canonical numeric IPv4 literals (decimal integer, hex, leading-zero octal, shorthand).
        if isAmbiguousNumericIpv4Literal(normalized) {
            return true
        }

        // Canonical IPv4 literal check via POSIX inet_pton.
        var addr4 = in_addr()
        if inet_pton(AF_INET, normalized, &addr4) == 1 {
            return isDisallowedIpv4(UInt32(bigEndian: addr4.s_addr))
        }

        // Canonical & non-canonical IPv6 literal check via POSIX inet_pton (handles ::ffff:, NAT64, 6to4, Teredo, ISATAP, ULA, link-local, loopback).
        var addr6 = in6_addr()
        if inet_pton(AF_INET6, normalized, &addr6) == 1 {
            let bytes = withUnsafeBytes(of: &addr6) { Array($0) }
            guard bytes.count == 16 else { return true }
            if let embedded = extractEmbeddedIpv4(fromIpv6Bytes: bytes), isDisallowedIpv4(embedded) {
                return true
            }
            let isAllZero = bytes.allSatisfy { $0 == 0 }
            let isLoopback = bytes[0..<15].allSatisfy { $0 == 0 } && bytes[15] == 1
            let isLinkLocal = bytes[0] == 0xFE && (bytes[1] & 0xC0) == 0x80
            let isSiteLocal = bytes[0] == 0xFE && (bytes[1] & 0xC0) == 0xC0
            let isUla = (bytes[0] & 0xFE) == 0xFC
            let isMulticast = bytes[0] == 0xFF
            let isDiscard = bytes[0] == 0x01 && bytes[1] == 0x00 && bytes[2..<8].allSatisfy { $0 == 0 }
            return isAllZero || isLoopback || isLinkLocal || isSiteLocal || isUla || isMulticast || isDiscard
        }

        // Reject malformed colon-containing host literals that failed inet_pton(AF_INET6).
        if normalized.contains(":") {
            return true
        }
        // Reject single-label internal LAN hostnames (e.g., "synology", "dispatcharr")
        // matching AppleNetworkAddressPolicy.isPrivateOrLanHost.
        if !normalized.contains(".") {
            return true
        }
        return false
    }

    private static func isAmbiguousNumericIpv4Literal(_ host: String) -> Bool {
        guard !host.isEmpty, !host.contains(":") else { return false }
        let parts = host.split(separator: ".", omittingEmptySubsequences: false).map(String.init)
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

    private static func packIpv4(_ a: UInt8, _ b: UInt8, _ c: UInt8, _ d: UInt8) -> UInt32 {
        (UInt32(a) << 24) | (UInt32(b) << 16) | (UInt32(c) << 8) | UInt32(d)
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

    private static func isDisallowedIpv4(_ ip: UInt32) -> Bool {
        let a = (ip >> 24) & 0xFF
        let b = (ip >> 16) & 0xFF
        let c = (ip >> 8) & 0xFF
        let isLoopback = (a == 127)
        let isLinkLocal = (a == 169 && b == 254)
        let isZeroNet = (a == 0)
        let isMulticastOrReserved = (a >= 224)
        let isIetfProtocol = (a == 192 && b == 0 && c == 0)
        let isRfc1918 = (a == 10) || (a == 172 && (16...31).contains(b)) || (a == 192 && b == 168)
        let isCgnat = (a == 100 && (64...127).contains(b))
        return isLoopback || isLinkLocal || isZeroNet || isMulticastOrReserved || isIetfProtocol || isRfc1918 || isCgnat
    }
}
