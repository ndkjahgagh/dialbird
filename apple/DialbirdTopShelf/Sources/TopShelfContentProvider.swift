import Foundation
import TVServices

/// tvOS Top Shelf provider reading sanitized snapshots from App Group `group.com.dialbird.app`
/// and deep-linking back into `dialbird://` playback targets without opening gated items when restricted.
final class TopShelfContentProvider: TVTopShelfContentProvider {
    override func loadTopShelfContent() async -> TVTopShelfContent? {
        guard let defaults = UserDefaults(suiteName: TopShelfSportsStore.appGroupId) else {
            return makeFallbackContent()
        }
        let snapshot: TopShelfSnapshot? = defaults.data(forKey: TopShelfSnapshot.defaultsKey).flatMap {
            try? JSONDecoder().decode(TopShelfSnapshot.self, from: $0)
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
                Self.configureArtwork(item, source: ch.logoUrl, shape: .square)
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
                item.playbackProgress = entry.progressFraction
                Self.configureArtwork(item, source: entry.artworkUrl, shape: .poster)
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
        let sportsAllowed = (snapshot?.sportsEnabled ?? true)
            && (sportsSnapshot?.sportsEnabled ?? false)
            && !(sportsSnapshot?.parentalRestricted ?? false)
            && !(snapshot?.parentalRestricted ?? false)
            && sportsFresh
        let liveSports = sportsAllowed ? (sportsSnapshot?.liveGames ?? []) : []
        if !liveSports.isEmpty {
            let items = liveSports.map { game in
                let item = TVTopShelfSectionedItem(identifier: "sport:\(game.gameId)")
                item.title = game.statusDetail.isEmpty ? game.title : "\(game.title) · \(game.statusDetail)"
                Self.configureArtwork(item, source: game.artworkUrl, shape: .hdtv)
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
        Self.configureArtwork(homeItem, source: nil, shape: .square)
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

    private static func configureArtwork(
        _ item: TVTopShelfSectionedItem,
        source: String?,
        shape: TVTopShelfSectionedItem.ImageShape
    ) {
        if let source, let remote = TopShelfImageUrlValidator.validatedHttpImageUrl(source) {
            item.imageShape = shape
            item.setImageURL(remote, for: .screenScale1x)
            item.setImageURL(remote, for: .screenScale2x)
            return
        }
        // Use bundled artwork for missing or rejected URLs, including restricted profiles.
        let bundle = Bundle(for: TopShelfContentProvider.self)
        item.imageShape = .square
        item.setImageURL(bundle.url(forResource: "ShelfMark-1x", withExtension: "png"), for: .screenScale1x)
        item.setImageURL(bundle.url(forResource: "ShelfMark-2x", withExtension: "png"), for: .screenScale2x)
    }
}
