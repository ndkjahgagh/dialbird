import SwiftUI
import ImageIO
import CryptoKit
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

    static func sheetPixelLimit(width: Int, height: Int, columns: Int, rows: Int) -> Int? {
        guard (1...16_384).contains(width), (1...16_384).contains(height),
              width * height <= 8192 * 8192, (1...128).contains(columns), (1...128).contains(rows),
              columns <= width, rows <= height else { return nil }
        // Keep the 16 MiB RGBA budget while letting wide sheets use more pixels
        // along the long edge than square sheets. The source and tile bounds still win.
        let aspect = Double(max(width, height)) / Double(min(width, height))
        let pixelLimit = min(4096, Int((4_194_304 * aspect).squareRoot()))
        return min(max(width, height), pixelLimit, max(columns * 352, rows * 198))
    }

    static func decodeSheet(_ data: Data, columns: Int, rows: Int) -> UIImage? {
        guard !Task.isCancelled,
              let source = CGImageSourceCreateWithData(data as CFData, nil),
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = properties[kCGImagePropertyPixelWidth] as? Int,
              let height = properties[kCGImagePropertyPixelHeight] as? Int,
              let limit = sheetPixelLimit(width: width, height: height, columns: columns, rows: rows)
        else { return nil }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: limit
        ]
        guard !Task.isCancelled,
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary),
              image.width >= columns, image.height >= rows else { return nil }
        return UIImage(cgImage: image)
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
            ApplePinnedHttpFetcher.defaultResolveUpstream(host: host, allowPrivateLan: allowLan)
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
    let mediaIdentity: [String]
    var isPlex: Bool = false

    @State private var loadedSheet: UIImage?
    @State private var loadedKey = ""
    @State private var preview: UIImage?
    @State private var previewTileKey = ""

    // Reuse a decoded sheet within the same authorized media item.
    // Hash length-delimited fields so no credential is embedded in cache keys.
    private var scope: String {
        let fields = mediaIdentity + [
            String(ApplePlexArtworkAuthStore.shared.observedEpoch),
            String(isPlex), String(spec.sessionOnly), String(spec.allowPrivateLan), spec.authHeaderValue
        ]
        let input = fields.map { "\($0.utf8.count):\($0)" }.joined()
        return Data(SHA256.hash(data: Data(input.utf8))).base64EncodedString()
    }

    private var sheetKey: String {
        "\(scope)|\(spec.gridColumns)x\(spec.gridRows)|\(spec.imageUrl)"
    }

    private var tileKey: String {
        "\(sheetKey)|\(spec.row),\(spec.column)"
    }

    private func renderTile(key: String, tileKey: String) async {
        guard key == loadedKey, let image = loadedSheet?.cgImage else { return }
        let cols = Int(spec.gridColumns), rows = Int(spec.gridRows)
        let col = Int(spec.column), row = Int(spec.row)
        guard col >= 0, row >= 0, col < cols, row < rows else { return }
        let worker = Task.detached(priority: .userInitiated) { () -> UIImage? in
            guard !Task.isCancelled else { return nil }
            let x = image.width * col / cols, y = image.height * row / rows
            let width = image.width * (col + 1) / cols - x
            let height = image.height * (row + 1) / rows - y
            return image.cropping(to: CGRect(x: x, y: y, width: width, height: height)).map { UIImage(cgImage: $0) }
        }
        let tile = await withTaskCancellationHandler {
            await worker.value
        } onCancel: {
            worker.cancel()
        }
        guard !Task.isCancelled, key == loadedKey, let tile else { return }
        previewTileKey = tileKey
        preview = tile
    }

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
                if previewTileKey == tileKey, let preview {
                    Image(uiImage: preview)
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
        .task(id: sheetKey) {
            if loadedKey != sheetKey {
                preview = nil
                loadedSheet = nil
                loadedKey = ""
            }
            await loadSheet(key: sheetKey)
        }
        .task(id: "\(loadedKey)|\(tileKey)") {
            await renderTile(key: sheetKey, tileKey: tileKey)
        }
    }

    private func loadSheet(key: String) async {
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

        let sheet: UIImage?
        if !spec.sessionOnly, let cached = TrickplaySpriteCache.shared.cachedSheet(forUrl: key) {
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
            let worker = Task.detached(priority: .utility) {
                TrickplaySpriteCache.decodeSheet(data, columns: cols, rows: rows)
            }
            sheet = await withTaskCancellationHandler {
                await worker.value
            } onCancel: {
                worker.cancel()
            }
            guard !Task.isCancelled, key == sheetKey, let sheet else { return }
            if !spec.sessionOnly { TrickplaySpriteCache.shared.storeSheet(sheet, forUrl: key) }
        }
        guard !Task.isCancelled, key == sheetKey, let sheet else { return }
        loadedKey = key
        loadedSheet = sheet
    }
}
