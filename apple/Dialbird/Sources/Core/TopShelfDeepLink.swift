import Foundation
#if os(tvOS)
import TVServices
#endif

/// Shared App Group Top Shelf sports entry consumed by `DialbirdTopShelf`.
struct TopShelfSportsEntry: Codable, Equatable {
    var gameId: String
    var title: String
    var leagueLabel: String
    var statusDetail: String
    var channelId: String? = nil
    var artworkUrl: String? = nil
}

struct TopShelfSportsSnapshot: Codable, Equatable {
    var sportsEnabled: Bool
    var parentalRestricted: Bool
    var liveGames: [TopShelfSportsEntry]
    var updatedAtEpochSec: Int64
}

enum TopShelfSportsStore {
    static let appGroupId = "group.com.dialbird.app"
    static let sportsDefaultsKey = "dialbird_top_shelf_sports_v1"

    static func sync(
        sportsEnabled: Bool,
        parentalRestricted: Bool,
        games: [TopShelfSportsEntry],
        suiteName: String = appGroupId
    ) {
        let gatedGames = (sportsEnabled && !parentalRestricted) ? Array(games.prefix(8)) : []
        let snapshot = TopShelfSportsSnapshot(
            sportsEnabled: sportsEnabled && !parentalRestricted,
            parentalRestricted: parentalRestricted,
            liveGames: gatedGames,
            updatedAtEpochSec: Int64(Date().timeIntervalSince1970)
        )
        guard let defaults = UserDefaults(suiteName: suiteName),
              let data = try? JSONEncoder().encode(snapshot) else {
            return
        }
        if let existing = defaults.data(forKey: sportsDefaultsKey),
           let prev = try? JSONDecoder().decode(TopShelfSportsSnapshot.self, from: existing),
           prev.sportsEnabled == snapshot.sportsEnabled,
           prev.parentalRestricted == snapshot.parentalRestricted,
           prev.liveGames == snapshot.liveGames {
            return
        }
        defaults.set(data, forKey: sportsDefaultsKey)
        #if os(tvOS)
        TVTopShelfContentProvider.topShelfContentDidChange()
        #endif
    }

    static func load(from defaults: UserDefaults) -> TopShelfSportsSnapshot? {
        guard let data = defaults.data(forKey: sportsDefaultsKey) else { return nil }
        return try? JSONDecoder().decode(TopShelfSportsSnapshot.self, from: data)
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
        guard parts.count == 2 else { return URL(string: "dialbird://home") }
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
                return URL(string: "dialbird://home")
            }
            let channelId = String(payload[..<lastColon])
            let startSec = String(payload[payload.index(after: lastColon)...])
            guard !channelId.isEmpty, Int64(startSec) != nil else {
                return URL(string: "dialbird://home")
            }
            var comps = URLComponents()
            comps.scheme = "dialbird"
            comps.host = "catchup"
            comps.queryItems = [
                URLQueryItem(name: "channelId", value: channelId),
                URLQueryItem(name: "startSec", value: startSec),
            ]
            return comps.url ?? URL(string: "dialbird://home")
        default:
            return URL(string: "dialbird://home")
        }
    }
}
