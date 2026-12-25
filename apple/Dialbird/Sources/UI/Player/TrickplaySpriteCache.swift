import SwiftUI
import UIKit
import DialbirdCore

/// In-memory sprite-sheet cache & redirect-safe non-disk-caching URLSession for Jellyfin Trickplay
/// and Plex seek previews. Private Plex frames (`spec.sessionOnly == true`) bypass shared memory/disk caches.
final class TrickplaySpriteCache: @unchecked Sendable {
    static let shared = TrickplaySpriteCache()
    private static let maxSheetBytes = 16 * 1024 * 1024

    private let cache: NSCache<NSString, UIImage> = {
        let c = NSCache<NSString, UIImage>()
        c.countLimit = 16
        c.totalCostLimit = 32 * 1024 * 1024
        return c
    }()

    private init() {}

    func cachedSheet(forUrl urlString: String) -> UIImage? {
        cache.object(forKey: urlString as NSString)
    }

    func storeSheet(_ image: UIImage, forUrl urlString: String) {
        let cost = ApplePlexArtworkAuthStore.decodedPixelByteCost(for: image)
        cache.setObject(image, forKey: urlString as NSString, cost: cost)
    }

    func clear() {
        cache.removeAllObjects()
    }

    static func maxAllowedBytes() -> Int {
        maxSheetBytes
    }

    static func isSafeTrickplayUrl(_ url: URL, allowPrivateLan: Bool) -> Bool {
        guard let scheme = url.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              url.user == nil,
              url.password == nil,
              let host = url.host?.trimmingCharacters(in: .whitespacesAndNewlines),
              !host.isEmpty else {
            return false
        }
        if AppleNetworkAddressPolicy.isLoopbackOrMetadataHost(host) {
            return false
        }
        if !allowPrivateLan && AppleNetworkAddressPolicy.isPrivateOrLanHost(host) {
            return false
        }
        return true
    }

    /// M004: Single-resolution IP-pinned trickplay fetch (no second unpinned DNS lookup).
    static func fetchSheetData(
        for request: URLRequest,
        allowPrivateLan: Bool,
        timeoutInterval: TimeInterval = 8,
        resolveUpstream: @escaping @Sendable (String, Bool) -> AppleNetworkAddressPolicy.UpstreamResolution = { host, allowLan in
            AppleNetworkAddressPolicy.resolveUpstream(host: host, allowPrivateLan: allowLan)
        }
    ) async -> Data? {
        guard let url = request.url,
              isSafeTrickplayUrl(url, allowPrivateLan: allowPrivateLan) else {
            return nil
        }
        return await ApplePinnedHttpFetcher.fetch(
            request: request,
            allowPrivateLan: allowPrivateLan,
            maxBytes: maxAllowedBytes(),
            timeoutInterval: timeoutInterval,
            resolveUpstream: resolveUpstream
        )?.data
    }
}

struct TrickplayTilePreviewView: View {
    @Environment(\.dialbirdTheme) private var theme
    let spec: JellyfinTrickplayTileSpec
    let timestampMs: Int64
    var isPlex: Bool = false

    @State private var tileImage: UIImage?

    private var previewSize: CGSize {
        let w: CGFloat = 176
        if spec.tileWidthPx > 0 && spec.tileHeightPx > 0 {
            let ratio = max(0.4, min(1.0, CGFloat(spec.tileHeightPx) / CGFloat(spec.tileWidthPx)))
            return CGSize(width: w, height: (w * ratio).rounded())
        }
        return CGSize(width: w, height: 99)
    }

    var body: some View {
        let size = previewSize
        VStack(spacing: 6) {
            ZStack {
                RoundedRectangle(cornerRadius: 8)
                    .fill(theme.overlayCard)
                if let tileImage {
                    Image(uiImage: tileImage)
                        .resizable()
                        .scaledToFill()
                } else {
                    Image(systemName: "photo.tv")
                        .foregroundStyle(theme.overlayTextMuted)
                }
            }
            .frame(width: size.width, height: size.height)
            .clipShape(RoundedRectangle(cornerRadius: 8))
            .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(theme.overlayBorder, lineWidth: 1))

            Text(DialbirdTimeFormatter.formatDuration(ms: timestampMs))
                .font(DialbirdTheme.font(11, weight: .bold).monospacedDigit())
                .foregroundStyle(theme.overlayText)
                .padding(.horizontal, 8)
                .padding(.vertical, 3)
                .background(Capsule().fill(theme.overlayCard))
        }
        .task(id: "\(spec.imageUrl)-\(spec.row)-\(spec.column)-\(spec.sessionOnly)") {
            await loadCroppedTile()
        }
    }

    private func loadCroppedTile() async {
        let trimmed = spec.imageUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let url = URL(string: trimmed),
              TrickplaySpriteCache.isSafeTrickplayUrl(url, allowPrivateLan: spec.allowPrivateLan) else {
            return
        }

        if spec.sessionOnly {
            do {
                try await Task.sleep(nanoseconds: 130_000_000)
            } catch {
                return
            }
            guard !Task.isCancelled else { return }
        }

        let cols = max(1, Int(spec.gridColumns))
        let rows = max(1, Int(spec.gridRows))
        let col = max(0, Int(spec.column))
        let row = max(0, Int(spec.row))

        let sheet: UIImage?
        if !spec.sessionOnly, let cached = TrickplaySpriteCache.shared.cachedSheet(forUrl: trimmed) {
            sheet = cached
        } else {
            var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 8)
            if !spec.authHeaderValue.isEmpty {
                req.setValue(spec.authHeaderValue, forHTTPHeaderField: "Authorization")
            }
            if isPlex || spec.sessionOnly {
                if let plexAuth = ApplePlexArtworkAuthStore.shared.tokenHeader(for: url) {
                    req.setValue(plexAuth.token, forHTTPHeaderField: "X-Plex-Token")
                }
            }
            guard let data = await TrickplaySpriteCache.fetchSheetData(
                for: req,
                allowPrivateLan: spec.allowPrivateLan
            ), !Task.isCancelled else {
                return
            }
            let decoded: UIImage? = await Task.detached(priority: .utility) {
                guard let raw = UIImage(data: data) else { return nil }
                return raw.preparingForDisplay() ?? raw
            }.value
            guard !Task.isCancelled, let decodedSheet = decoded else { return }
            if !spec.sessionOnly {
                TrickplaySpriteCache.shared.storeSheet(decodedSheet, forUrl: trimmed)
            }
            sheet = decodedSheet
        }

        guard !Task.isCancelled, let sheet else { return }
        if cols == 1 && rows == 1 {
            tileImage = sheet
            return
        }
        let cropped: UIImage? = await Task.detached(priority: .utility) {
            guard let cgSheet = sheet.cgImage else { return nil }
            let cellW = max(1, cgSheet.width / cols)
            let cellH = max(1, cgSheet.height / rows)
            let cropX = min(col * cellW, max(0, cgSheet.width - cellW))
            let cropY = min(row * cellH, max(0, cgSheet.height - cellH))
            let rect = CGRect(x: cropX, y: cropY, width: cellW, height: cellH)
            return cgSheet.cropping(to: rect).map { UIImage(cgImage: $0) }
        }.value
        guard !Task.isCancelled, let cropped else { return }
        tileImage = cropped
    }
}
