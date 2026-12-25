import Foundation
import TVServices

private struct SharedTopShelfChannelEntry: Codable {
    var channelId: String
    var title: String
    var programTitle: String
    var badge: String
    var logoUrl: String?
}

private struct SharedTopShelfResumeEntry: Codable {
    var itemKey: String
    var title: String
    var progressFraction: Double
    var artworkUrl: String?
}

private struct SharedTopShelfSnapshot: Codable {
    var parentalRestricted: Bool
    var favoriteChannels: [SharedTopShelfChannelEntry]
    var continueWatching: [SharedTopShelfResumeEntry]
    var updatedAtEpochSec: Int64
    var hasFavorites: Bool?
    var sportsEnabled: Bool?
    var liveGames: [TopShelfSportsEntry]?
}

/// tvOS Top Shelf provider reading sanitized snapshots from App Group `group.com.dialbird.app`
/// and deep-linking back into `dialbird://` playback targets without opening gated items when restricted.
final class TopShelfContentProvider: TVTopShelfContentProvider {
    private static let appGroupId = "group.com.dialbird.app"
    private static let snapshotKey = "dialbird_top_shelf_snapshot_v1"

    override func loadTopShelfContent() async -> TVTopShelfContent? {
        guard let defaults = UserDefaults(suiteName: Self.appGroupId) else {
            return makeFallbackContent()
        }
        let snapshot: SharedTopShelfSnapshot? = defaults.data(forKey: Self.snapshotKey).flatMap {
            try? JSONDecoder().decode(SharedTopShelfSnapshot.self, from: $0)
        }
        let sportsSnapshot = TopShelfSportsStore.load(from: defaults)

        if snapshot?.parentalRestricted == true {
            return makeFallbackContent()
        }

        var sections: [TVTopShelfItemCollection<TVTopShelfSectionedItem>] = []

        if let snapshot, !snapshot.favoriteChannels.isEmpty {
            let items = snapshot.favoriteChannels.map { ch in
                let item = TVTopShelfSectionedItem(identifier: "ch:\(ch.channelId)")
                let cleanBadge = ch.badge.trimmingCharacters(in: .whitespacesAndNewlines)
                item.title = cleanBadge.isEmpty ? ch.title : "\(ch.title) · \(cleanBadge)"
                item.imageShape = .hdtv
                if let logoStr = ch.logoUrl,
                   let imageUrl = Self.validatedHttpImageUrl(logoStr) {
                    item.setImageURL(imageUrl, for: .screenScale1x)
                    item.setImageURL(imageUrl, for: .screenScale2x)
                }
                if let url = TopShelfDeepLink.channelDeepLinkUrl(channelId: ch.channelId) {
                    item.displayAction = TVTopShelfAction(url: url)
                    item.playAction = TVTopShelfAction(url: url)
                }
                return item
            }
            let section = TVTopShelfItemCollection(items: items)
            // A-BUG-4: Avoid labeling fallback non-favorite channels as Favorites.
            section.title = Self.localized(snapshot.hasFavorites == false ? "nav_tv_guide" : "nav_favorites")
            sections.append(section)
        }

        if let snapshot, !snapshot.continueWatching.isEmpty {
            let items = snapshot.continueWatching.compactMap { entry -> TVTopShelfSectionedItem? in
                guard let url = TopShelfDeepLink.deepLinkUrl(forItemKey: entry.itemKey) else { return nil }
                let item = TVTopShelfSectionedItem(identifier: "cw:\(entry.itemKey)")
                item.title = entry.title
                item.imageShape = .poster
                item.playbackProgress = entry.progressFraction
                if let artStr = entry.artworkUrl,
                   let imageUrl = Self.validatedHttpImageUrl(artStr) {
                    item.setImageURL(imageUrl, for: .screenScale1x)
                    item.setImageURL(imageUrl, for: .screenScale2x)
                }
                item.displayAction = TVTopShelfAction(url: url)
                item.playAction = TVTopShelfAction(url: url)
                return item
            }
            if !items.isEmpty {
                let section = TVTopShelfItemCollection(items: items)
                section.title = Self.localized("home_continue_watching_title")
                sections.append(section)
            }
        }

        let nowSec = Int64(Date().timeIntervalSince1970)
        let sportsFresh = sportsSnapshot.map { !$0.expired(at: nowSec) } ?? false
        let sportsAllowed = (sportsSnapshot?.sportsEnabled ?? snapshot?.sportsEnabled ?? false)
            && !(sportsSnapshot?.parentalRestricted ?? false)
            && !(snapshot?.parentalRestricted ?? false)
            && sportsFresh
        let liveSports = sportsAllowed ? (sportsSnapshot?.liveGames ?? []) : []
        if !liveSports.isEmpty {
            let items = liveSports.map { game in
                let item = TVTopShelfSectionedItem(identifier: "sport:\(game.gameId)")
                item.title = game.statusDetail.isEmpty ? game.title : "\(game.title) · \(game.statusDetail)"
                item.imageShape = .hdtv
                if let artStr = game.artworkUrl,
                   let imageUrl = Self.validatedHttpImageUrl(artStr) {
                    item.setImageURL(imageUrl, for: .screenScale1x)
                    item.setImageURL(imageUrl, for: .screenScale2x)
                }
                if let url = TopShelfDeepLink.sportsGameDeepLinkUrl(gameId: game.gameId, channelId: game.channelId) {
                    item.displayAction = TVTopShelfAction(url: url)
                    item.playAction = TVTopShelfAction(url: url)
                }
                return item
            }
            let section = TVTopShelfItemCollection(items: items)
            section.title = Self.localized("sports_live_now")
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

    private static func localized(_ key: String) -> String {
        NSLocalizedString(
            key,
            tableName: "TopShelf",
            bundle: Bundle(for: TopShelfContentProvider.self),
            comment: ""
        )
    }

    private static func validatedHttpImageUrl(_ raw: String) -> URL? {
        TopShelfImageUrlValidator.validatedHttpImageUrl(raw)
    }
}
