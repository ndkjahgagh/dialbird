import Foundation
import TVServices

private struct SharedTopShelfChannelEntry: Codable {
    var channelId: String
    var title: String
    var programTitle: String
    var badge: String
}

private struct SharedTopShelfResumeEntry: Codable {
    var itemKey: String
    var title: String
    var progressFraction: Double
}

private struct SharedTopShelfSnapshot: Codable {
    var parentalRestricted: Bool
    var favoriteChannels: [SharedTopShelfChannelEntry]
    var continueWatching: [SharedTopShelfResumeEntry]
    var updatedAtEpochSec: Int64
}

/// tvOS Top Shelf provider reading sanitized snapshots from App Group `group.com.dialbird.app`
/// and deep-linking back into `dialbird://` playback targets without opening gated items when restricted.
final class TopShelfContentProvider: TVTopShelfContentProvider {
    private static let appGroupId = "group.com.dialbird.app"
    private static let snapshotKey = "dialbird_top_shelf_snapshot_v1"

    override func loadTopShelfContent() async -> TVTopShelfContent? {
        guard let defaults = UserDefaults(suiteName: Self.appGroupId),
              let data = defaults.data(forKey: Self.snapshotKey),
              let snapshot = try? JSONDecoder().decode(SharedTopShelfSnapshot.self, from: data),
              !snapshot.parentalRestricted else {
            return makeFallbackContent()
        }

        var sections: [TVTopShelfItemCollection<TVTopShelfSectionedItem>] = []

        if !snapshot.favoriteChannels.isEmpty {
            let items = snapshot.favoriteChannels.map { ch in
                let item = TVTopShelfSectionedItem(identifier: "ch:\(ch.channelId)")
                item.title = ch.title
                item.imageShape = .hdtv
                if let encoded = ch.channelId.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed),
                   let url = URL(string: "dialbird://channel/\(encoded)") {
                    item.displayAction = TVTopShelfAction(url: url)
                    item.playAction = TVTopShelfAction(url: url)
                }
                return item
            }
            let section = TVTopShelfItemCollection(items: items)
            section.title = NSLocalizedString("nav_favorites", comment: "")
            sections.append(section)
        }

        if !snapshot.continueWatching.isEmpty {
            let items = snapshot.continueWatching.map { entry in
                let item = TVTopShelfSectionedItem(identifier: "cw:\(entry.itemKey)")
                item.title = entry.title
                item.imageShape = .poster
                item.playbackProgress = entry.progressFraction
                if let url = Self.deepLinkUrl(forItemKey: entry.itemKey) {
                    item.displayAction = TVTopShelfAction(url: url)
                    item.playAction = TVTopShelfAction(url: url)
                }
                return item
            }
            let section = TVTopShelfItemCollection(items: items)
            section.title = NSLocalizedString("home_continue_watching_title", comment: "")
            sections.append(section)
        }

        guard !sections.isEmpty else {
            return makeFallbackContent()
        }
        return TVTopShelfSectionedContent(sections: sections)
    }

    private func makeFallbackContent() -> TVTopShelfContent {
        let homeItem = TVTopShelfSectionedItem(identifier: "dialbird:home")
        homeItem.title = "Dialbird"
        if let url = URL(string: "dialbird://home") {
            homeItem.displayAction = TVTopShelfAction(url: url)
        }
        let section = TVTopShelfItemCollection(items: [homeItem])
        section.title = "Dialbird"
        return TVTopShelfSectionedContent(sections: [section])
    }

    private static func deepLinkUrl(forItemKey itemKey: String) -> URL? {
        let parts = itemKey.split(separator: ":", maxSplits: 1).map(String.init)
        guard parts.count == 2 else { return URL(string: "dialbird://home") }
        let kind = parts[0]
        let rawId = parts[1].addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? parts[1]
        switch kind {
        case "recording":
            return URL(string: "dialbird://recording/\(rawId)")
        case "replay":
            return URL(string: "dialbird://replay/\(rawId)")
        case "catchup":
            let sub = parts[1].split(separator: ":").map(String.init)
            if sub.count == 2 {
                return URL(string: "dialbird://catchup?channelId=\(sub[0])&startSec=\(sub[1])")
            }
            return URL(string: "dialbird://home")
        default:
            return URL(string: "dialbird://home")
        }
    }
}
