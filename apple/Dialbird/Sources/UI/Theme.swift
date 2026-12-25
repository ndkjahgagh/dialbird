import SwiftUI
import UIKit
import CoreImage
import CryptoKit
import ImageIO
import DialbirdCore

/// Shared GPU-backed Core Image context to avoid per-render allocations (e.g. QR code rendering).
final class DialbirdSharedCIContext: @unchecked Sendable {
    private static let holder = DialbirdSharedCIContext()
    private let context = CIContext()

    private init() {}

    static func createCGImage(_ image: CIImage, from rect: CGRect) -> CGImage? {
        holder.context.createCGImage(image, from: rect)
    }
}

struct DialbirdTheme: Equatable {
    let tokens: DialbirdPaletteTokenSet
    let isTv: Bool

    static func == (lhs: DialbirdTheme, rhs: DialbirdTheme) -> Bool {
        lhs.isTv == rhs.isTv && lhs.tokens == rhs.tokens
    }

    var isDark: Bool { tokens.isDark }
    var canvas: Color { Self.color(tokens.canvas) }
    var drawer: Color { Self.color(tokens.drawer) }
    var card: Color { Self.color(tokens.card) }
    var cardFocused: Color { Self.color(tokens.cardFocused) }
    var pillIdle: Color { Self.color(tokens.pillIdle) }
    var pillTextIdle: Color { Self.color(tokens.pillTextIdle) }
    var textPrimary: Color { Self.color(tokens.textPrimary) }
    var onAccent: Color { Self.color(tokens.onAccent) }
    var textMuted: Color { Self.color(tokens.textMuted) }
    var textSubtle: Color { Self.color(tokens.textSubtle) }
    var accent: Color { Self.color(tokens.accent) }
    var accentText: Color { Self.color(tokens.accentText) }
    var liveGreen: Color { Self.color(tokens.liveGreen) }
    var error: Color { Self.color(tokens.error) }
    var warning: Color { Self.color(tokens.warning) }
    var borderSubtle: Color { Self.color(tokens.borderSubtle) }
    var cardDivider: Color { Self.color(tokens.cardDivider) }
    var fieldOutline: Color { Self.color(tokens.fieldOutline) }
    var focusRing: Color { Self.color(tokens.focusRing) }
    var overlayCard: Color { Self.color(tokens.overlayCard) }
    var overlayCardFocused: Color { Self.color(tokens.overlayCardFocused) }
    var overlayPillIdle: Color { Self.color(tokens.overlayPillIdle) }
    var overlayText: Color { Self.color(tokens.overlayText) }
    var overlayTextMuted: Color { Self.color(tokens.overlayTextMuted) }
    var overlayBorder: Color { Self.color(tokens.overlayBorder) }

    private final class FontCacheStore: @unchecked Sendable {
        private let lock = NSLock()
        private var availabilityCache: [String: Bool] = [:]
        private var fontCache: [String: Font] = [:]

        func resolveFont(familyName: String, weightTag: String, size: CGFloat, weight: Font.Weight) -> Font {
            let cacheKey = "\(familyName)|\(weightTag)|\(size)"
            lock.lock()
            defer { lock.unlock() }
            if let cached = fontCache[cacheKey] {
                return cached
            }
            let available: Bool
            if let cachedAvail = availabilityCache[familyName] {
                available = cachedAvail
            } else {
                available = (UIFont(name: familyName, size: 14) != nil)
                availabilityCache[familyName] = available
            }
            let resolved = available
                ? Font.custom(familyName, size: size)
                : Font.system(size: size, weight: weight, design: .default)
            fontCache[cacheKey] = resolved
            return resolved
        }
    }

    private static let fontStore = FontCacheStore()

    var darkOverlayTheme: DialbirdTheme {
        isDark ? self : DialbirdTheme(tokens: DialbirdPaletteTokens.shared.CinemaGlassDark, isTv: isTv)
    }

    static func resolveIsDark(
        mode: AppThemeMode,
        systemScheme: ColorScheme,
        lightStartMin: Int32,
        darkStartMin: Int32,
        now: Date = Date(),
        timeZone: TimeZone = .current
    ) -> Bool {
        switch mode {
        case .light:
            return false
        case .darkOled:
            return true
        case .scheduled:
            var cal = Calendar(identifier: .gregorian)
            cal.timeZone = timeZone
            let comps = cal.dateComponents([.hour, .minute], from: now)
            let nowMin = Int32((comps.hour ?? 12) * 60 + (comps.minute ?? 0))
            let lightStart = max(0, min(1439, lightStartMin))
            let darkStart = max(0, min(1439, darkStartMin))
            let isDaytime: Bool
            if lightStart == darkStart {
                isDaytime = false
            } else if lightStart < darkStart {
                isDaytime = nowMin >= lightStart && nowMin < darkStart
            } else {
                isDaytime = nowMin >= lightStart || nowMin < darkStart
            }
            return !isDaytime
        default:
            return systemScheme == .dark
        }
    }

    static func adjustedScheduleMinute(candidate: Int, delta: Int, otherBoundary: Int) -> Int {
        let normalized = ((candidate % 1440) + 1440) % 1440
        let other = ((otherBoundary % 1440) + 1440) % 1440
        if normalized != other {
            return normalized
        }
        let nudge = delta >= 0 ? 30 : -30
        return ((normalized + nudge) % 1440 + 1440) % 1440
    }

    static func nextScheduleBoundaryDate(
        after now: Date,
        timeZone: TimeZone,
        lightStartMin: Int32,
        darkStartMin: Int32
    ) -> Date? {
        let lightStart = max(0, min(1439, Int(lightStartMin)))
        let darkStart = max(0, min(1439, Int(darkStartMin)))
        guard lightStart != darkStart else { return nil }
        // The current offset is valid until the next clock transition. Wake there first
        // so a missing 02:30 resolves at 03:00 and a repeated 01:30 fires both times.
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone(secondsFromGMT: timeZone.secondsFromGMT(for: now)) ?? timeZone
        let midnight = cal.startOfDay(for: now)
        var candidates: [Date] = []
        if let transition = timeZone.nextDaylightSavingTimeTransition(after: now), transition > now {
            candidates.append(transition)
        }
        for minute in [lightStart, darkStart] {
            let today = midnight.addingTimeInterval(TimeInterval(minute * 60))
            candidates.append(today > now ? today : today.addingTimeInterval(86_400))
        }
        return candidates.min()
    }

    static func resolve(
        mode: AppThemeMode,
        systemScheme: ColorScheme,
        lightStartMin: Int32,
        darkStartMin: Int32,
        isTv: Bool,
        now: Date = Date(),
        timeZone: TimeZone = .current
    ) -> DialbirdTheme {
        let resolvedDark = resolveIsDark(
            mode: mode,
            systemScheme: systemScheme,
            lightStartMin: lightStartMin,
            darkStartMin: darkStartMin,
            now: now,
            timeZone: timeZone
        )
        let palette = DialbirdPaletteTokens.shared
        let tokens: DialbirdPaletteTokenSet = resolvedDark ? palette.CinemaGlassDark : palette.CinemaGlassLight
        return DialbirdTheme(tokens: tokens, isTv: isTv)
    }

    static func color(_ argb: Int64) -> Color {
        let u = UInt64(bitPattern: argb)
        let a = Double((u >> 24) & 0xFF) / 255.0
        let r = Double((u >> 16) & 0xFF) / 255.0
        let g = Double((u >> 8) & 0xFF) / 255.0
        let b = Double(u & 0xFF) / 255.0
        return Color(.sRGB, red: r, green: g, blue: b, opacity: a)
    }

    static func color(hex: String, fallback: Color = Color(red: 0.22, green: 0.74, blue: 0.97)) -> Color {
        let clean = hex.trimmingCharacters(in: CharacterSet(charactersIn: "# \t\n\r"))
        guard clean.count == 6, let rgb = UInt64(clean, radix: 16) else {
            return fallback
        }
        let r = Double((rgb >> 16) & 0xFF) / 255.0
        let g = Double((rgb >> 8) & 0xFF) / 255.0
        let b = Double(rgb & 0xFF) / 255.0
        return Color(.sRGB, red: r, green: g, blue: b, opacity: 1.0)
    }

    static func font(_ size: CGFloat, weight: Font.Weight = .regular) -> Font {
        let familyName: String
        let weightTag: String
        switch weight {
        case .bold, .heavy, .black:
            familyName = "IBMPlexSans-Bold"
            weightTag = "bold"
        case .semibold:
            familyName = "IBMPlexSans-SemiBold"
            weightTag = "semibold"
        case .medium:
            familyName = "IBMPlexSans-Medium"
            weightTag = "medium"
        default:
            familyName = "IBMPlexSans-Regular"
            weightTag = "regular"
        }
        return fontStore.resolveFont(
            familyName: familyName,
            weightTag: weightTag,
            size: size,
            weight: weight
        )
    }
}

private struct DialbirdThemeEnvironmentKey: EnvironmentKey {
    static let defaultValue = DialbirdTheme(tokens: DialbirdPaletteTokens.shared.CinemaGlassDark, isTv: false)
}

private struct DialbirdExpandedRailShowsStatusKey: EnvironmentKey {
    static let defaultValue = false
}

extension EnvironmentValues {
    var dialbirdTheme: DialbirdTheme {
        get { self[DialbirdThemeEnvironmentKey.self] }
        set { self[DialbirdThemeEnvironmentKey.self] = newValue }
    }

    var dialbirdExpandedRailShowsStatus: Bool {
        get { self[DialbirdExpandedRailShowsStatusKey.self] }
        set { self[DialbirdExpandedRailShowsStatusKey.self] = newValue }
    }
}

extension View {
    @ViewBuilder
    func dialbirdTextFieldStyle() -> some View {
        #if os(tvOS)
        self.textFieldStyle(.automatic)
        #else
        self.textFieldStyle(.roundedBorder)
        #endif
    }
}

/// Focus-aware button style that restores clear scale, accent border, and glow feedback on tvOS
/// (and tactile pressed feedback on iOS/iPadOS) for custom card/pill controls.
struct DialbirdFocusButtonStyle: ButtonStyle {
    var cornerRadius: CGFloat = 14
    var focusedScale: CGFloat = 1.04
    var showFocusRing: Bool = true

    func makeBody(configuration: Configuration) -> some View {
        FocusButtonBody(
            configuration: configuration,
            cornerRadius: cornerRadius,
            focusedScale: focusedScale,
            showFocusRing: showFocusRing
        )
    }

    private struct FocusButtonBody: View {
        @Environment(\.dialbirdTheme) private var theme
        @Environment(\.isFocused) private var isFocused
        @Environment(\.accessibilityReduceMotion) private var reduceMotion
        let configuration: Configuration
        let cornerRadius: CGFloat
        let focusedScale: CGFloat
        let showFocusRing: Bool

        var body: some View {
            #if os(tvOS)
            configuration.label
                .contentShape(RoundedRectangle(cornerRadius: cornerRadius, style: .continuous))
                .overlay {
                    if showFocusRing && isFocused {
                        ZStack {
                            RoundedRectangle(cornerRadius: cornerRadius + 2, style: .continuous)
                                .strokeBorder(theme.canvas, lineWidth: 2)
                                .padding(-2)
                            RoundedRectangle(cornerRadius: cornerRadius + 5, style: .continuous)
                                .strokeBorder(theme.focusRing, lineWidth: 3)
                                .padding(-5)
                        }
                        .allowsHitTesting(false)
                    }
                }
                .scaleEffect(reduceMotion ? 1.0 : (configuration.isPressed ? 0.98 : (isFocused ? focusedScale : 1.0)))
                .shadow(
                    color: (!reduceMotion && isFocused) ? theme.focusRing.opacity(0.45) : .clear,
                    radius: (!reduceMotion && isFocused) ? 12 : 0,
                    x: 0,
                    y: (!reduceMotion && isFocused) ? 4 : 0
                )
                .animation(reduceMotion ? nil : .easeOut(duration: 0.14), value: isFocused)
                .animation(reduceMotion ? nil : .easeOut(duration: 0.1), value: configuration.isPressed)
            #else
            configuration.label
                .contentShape(RoundedRectangle(cornerRadius: cornerRadius, style: .continuous))
                .overlay {
                    if showFocusRing && isFocused {
                        ZStack {
                            RoundedRectangle(cornerRadius: cornerRadius + 2, style: .continuous)
                                .strokeBorder(theme.canvas, lineWidth: 2)
                                .padding(-2)
                            RoundedRectangle(cornerRadius: cornerRadius + 4, style: .continuous)
                                .strokeBorder(theme.focusRing, lineWidth: 2)
                                .padding(-4)
                        }
                        .allowsHitTesting(false)
                    }
                }
                .scaleEffect(reduceMotion ? 1.0 : (configuration.isPressed ? 0.98 : 1.0))
                .opacity(configuration.isPressed ? 0.88 : 1.0)
                .animation(reduceMotion ? nil : .easeOut(duration: 0.1), value: configuration.isPressed)
            #endif
        }
    }
}

extension ButtonStyle where Self == DialbirdFocusButtonStyle {
    static var dialbirdFocus: DialbirdFocusButtonStyle {
        DialbirdFocusButtonStyle()
    }

    static var dialbirdPillFocus: DialbirdFocusButtonStyle {
        DialbirdFocusButtonStyle(cornerRadius: 999, focusedScale: 1.05)
    }

    static func dialbirdFocus(
        cornerRadius: CGFloat = 14,
        focusedScale: CGFloat = 1.04,
        showFocusRing: Bool = true
    ) -> DialbirdFocusButtonStyle {
        DialbirdFocusButtonStyle(
            cornerRadius: cornerRadius,
            focusedScale: focusedScale,
            showFocusRing: showFocusRing
        )
    }
}

struct DialbirdSurfaceCard<Content: View>: View {
    @Environment(\.dialbirdTheme) private var theme
    var isSelected: Bool = false
    var padding: CGFloat = 14
    @ViewBuilder let content: () -> Content

    var body: some View {
        content()
            .padding(padding)
            .background(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .fill(isSelected ? theme.cardFocused : theme.card)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .strokeBorder(isSelected ? theme.focusRing : theme.cardDivider, lineWidth: isSelected ? 2 : 1)
            )
    }
}

struct DialbirdPill: View {
    @Environment(\.dialbirdTheme) private var theme
    let title: String
    var isSelected: Bool = false
    var icon: String? = nil

    var body: some View {
        HStack(spacing: 6) {
            if let icon {
                Image(systemName: icon)
                    .font(.system(size: 12, weight: .semibold))
            }
            Text(title)
                .font(DialbirdTheme.font(13, weight: isSelected ? .semibold : .medium))
                .lineLimit(1)
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 7)
        .accessibilityAddTraits(isSelected ? .isSelected : [])
        .foregroundStyle(isSelected ? theme.onAccent : theme.pillTextIdle)
        .background(
            Capsule(style: .continuous)
                .fill(isSelected ? theme.accent : theme.pillIdle)
        )
        .overlay(
            Capsule(style: .continuous)
                .strokeBorder(isSelected ? theme.focusRing : theme.borderSubtle.opacity(0.45), lineWidth: 1)
        )
    }
}

/// Thread-safe origin-scoped Plex artwork token store so `DialbirdAsyncImage` attaches `X-Plex-Token`
/// strictly to the active Plex server origin without embedding tokens in image URLs, and purges cached
/// images/epochs on Home user switch or lock.
final class ApplePlexArtworkAuthStore: @unchecked Sendable {
    static let shared = ApplePlexArtworkAuthStore()
    private let lock = NSLock()
    private var allowedOrigin: String = ""
    private var token: String = ""
    private var authEpoch: UInt64 = 1
    private let imageCache: NSCache<NSString, UIImage> = {
        let c = NSCache<NSString, UIImage>()
        c.countLimit = 256
        c.totalCostLimit = 48 * 1024 * 1024
        return c
    }()
    private let publicImageCache: NSCache<NSString, UIImage> = {
        let c = NSCache<NSString, UIImage>()
        c.countLimit = 400
        c.totalCostLimit = 32 * 1024 * 1024
        return c
    }()
    private let diskQueue = DispatchQueue(label: "com.dialbird.artwork.diskcache", qos: .utility)
    private let diskLogoCacheDir: URL = {
        let base = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return base
            .appendingPathComponent("Dialbird", isDirectory: true)
            .appendingPathComponent("LogoCache", isDirectory: true)
    }()
    private var diskWriteCount: Int = 0
    private static let maxDiskLogoCacheBytes: Int64 = 64 * 1024 * 1024
    private static let maxDiskLogoCacheFiles: Int = 2_000
    private static let maxSingleLogoDiskBytes: Int = 2 * 1024 * 1024

    private init() {}

    var currentEpoch: UInt64 {
        lock.lock()
        defer { lock.unlock() }
        return authEpoch
    }

    func update(baseUrl: String, token: String) {
        let origin = Self.normalizedOrigin(for: baseUrl) ?? ""
        let cleanToken = origin.isEmpty ? "" : token.trimmingCharacters(in: .whitespacesAndNewlines)
        var changed = false
        var purged = false
        lock.lock()
        if allowedOrigin != origin || self.token != cleanToken {
            allowedOrigin = origin
            self.token = cleanToken
            authEpoch &+= 1
            imageCache.removeAllObjects()
            changed = true
            purged = origin.isEmpty || cleanToken.isEmpty
        }
        lock.unlock()
        if changed && purged {
            URLCache.shared.removeAllCachedResponses()
        }
    }

    func clearAndPurgeCache() {
        lock.lock()
        allowedOrigin = ""
        token = ""
        authEpoch &+= 1
        imageCache.removeAllObjects()
        publicImageCache.removeAllObjects()
        lock.unlock()
        URLCache.shared.removeAllCachedResponses()
        let dir = diskLogoCacheDir
        diskQueue.async {
            try? FileManager.default.removeItem(at: dir)
        }
    }

    private func diskCacheFileURL(forUrl urlString: String) -> URL {
        let digest = SHA256.hash(data: Data(urlString.utf8))
        let hex = digest.map { String(format: "%02x", $0) }.joined()
        return diskLogoCacheDir.appendingPathComponent(hex, isDirectory: false)
    }

    /// Reads cached public (unauthenticated) logo bytes from disk (`A-PERF-4`).
    func readDiskCachedPublicLogoData(forUrl urlString: String) -> Data? {
        let fileURL = diskCacheFileURL(forUrl: urlString)
        guard let data = try? Data(contentsOf: fileURL), !data.isEmpty, data.count <= Self.maxSingleLogoDiskBytes else {
            return nil
        }
        return data
    }

    /// Persists public (unauthenticated) channel logo bytes atomically into bounded `.cachesDirectory/Dialbird/LogoCache`.
    func storeDiskCachedPublicLogoData(_ data: Data, forUrl urlString: String) {
        guard !data.isEmpty, data.count <= Self.maxSingleLogoDiskBytes else { return }
        let fileURL = diskCacheFileURL(forUrl: urlString)
        let dir = diskLogoCacheDir
        diskQueue.async { [weak self] in
            let fm = FileManager.default
            if !fm.fileExists(atPath: dir.path) {
                try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
            }
            try? data.write(to: fileURL, options: .atomic)
            guard let self else { return }
            self.diskWriteCount += 1
            if self.diskWriteCount % 64 == 0 {
                self.pruneDiskLogoCacheLocked(dir: dir)
            }
        }
    }

    private func pruneDiskLogoCacheLocked(dir: URL) {
        let fm = FileManager.default
        let keys: [URLResourceKey] = [.fileSizeKey, .contentModificationDateKey]
        guard let urls = try? fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: keys, options: .skipsHiddenFiles) else {
            return
        }
        var items: [(url: URL, size: Int64, mtime: Date)] = []
        items.reserveCapacity(urls.count)
        var totalBytes: Int64 = 0
        for u in urls {
            guard let vals = try? u.resourceValues(forKeys: Set(keys)) else { continue }
            let sz = Int64(vals.fileSize ?? 0)
            let dt = vals.contentModificationDate ?? .distantPast
            totalBytes += sz
            items.append((u, sz, dt))
        }
        guard totalBytes > Self.maxDiskLogoCacheBytes || items.count > Self.maxDiskLogoCacheFiles else { return }
        items.sort { $0.mtime < $1.mtime }
        var remainingCount = items.count
        for entry in items {
            if totalBytes <= (Self.maxDiskLogoCacheBytes * 3) / 4 && remainingCount <= (Self.maxDiskLogoCacheFiles * 3) / 4 {
                break
            }
            if (try? fm.removeItem(at: entry.url)) != nil {
                totalBytes -= entry.size
                remainingCount -= 1
            }
        }
    }

    func tokenHeader(for requestUrl: URL) -> (token: String, epoch: UInt64)? {
        guard let reqOrigin = Self.normalizedOrigin(for: requestUrl) else { return nil }
        lock.lock()
        let ok = !allowedOrigin.isEmpty && reqOrigin == allowedOrigin && !token.isEmpty
        let res: (String, UInt64)? = ok ? (token, authEpoch) : nil
        lock.unlock()
        return res
    }

    func cachedImage(forUrl urlString: String, epoch: UInt64) -> UIImage? {
        imageCache.object(forKey: "\(epoch)|\(urlString)" as NSString)
    }

    func storeCachedImage(_ image: UIImage, forUrl urlString: String, epoch: UInt64) {
        lock.lock()
        let activeEpoch = authEpoch
        lock.unlock()
        guard epoch == activeEpoch else { return }
        let cost = Self.decodedPixelByteCost(for: image)
        imageCache.setObject(image, forKey: "\(epoch)|\(urlString)" as NSString, cost: cost)
    }

    func cachedPublicImage(forUrl urlString: String) -> UIImage? {
        publicImageCache.object(forKey: urlString as NSString)
    }

    func storeCachedPublicImage(_ image: UIImage, forUrl urlString: String) {
        let cost = Self.decodedPixelByteCost(for: image)
        publicImageCache.setObject(image, forKey: urlString as NSString, cost: cost)
    }

    static func decodedPixelByteCost(for image: UIImage) -> Int {
        if let cg = image.cgImage {
            return max(1, cg.bytesPerRow * cg.height)
        }
        let widthPx = max(1, Int((image.size.width * image.scale).rounded()))
        let heightPx = max(1, Int((image.size.height * image.scale).rounded()))
        return max(1, widthPx * heightPx * 4)
    }

    static func isSafeImageUrl(_ url: URL, attachMediaServerAuth: Bool) -> Bool {
        guard let scheme = url.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              let rawHost = url.host?.trimmingCharacters(in: .whitespacesAndNewlines),
              !rawHost.isEmpty,
              url.user == nil,
              url.password == nil else {
            return false
        }
        if AppleNetworkAddressPolicy.isLoopbackOrMetadataHost(rawHost) {
            return false
        }
        if !attachMediaServerAuth && AppleNetworkAddressPolicy.isPrivateOrLanHost(rawHost) {
            // M237: Allow channel logos from user-configured private-LAN sources (Dispatcharr, TVHeadend, Jellyfin, LAN M3U)
            // while keeping unconfigured LAN hosts strictly blocked.
            return LanArtworkOriginPolicy.shared.isConfiguredLanArtworkUrl(rawUrl: url.absoluteString)
        }
        return true
    }

    static func allowPrivateLanForArtwork(url: URL, attachMediaServerAuth: Bool) -> Bool {
        let rawUrl = url.absoluteString
        if LanArtworkOriginPolicy.shared.isConfiguredLanArtworkUrl(rawUrl: rawUrl) {
            return true
        }
        if attachMediaServerAuth {
            return shared.tokenHeader(for: url) != nil
                || !(IptvHttpClient.Companion.shared.resolveJellyfinArtworkAuthHeader(allowedOriginUrl: rawUrl) ?? "").isEmpty
        }
        return false
    }

    /// M004: Single-resolution IP-pinned artwork fetch (no second unpinned DNS lookup).
    static func fetchArtworkData(
        for request: URLRequest,
        attachMediaServerAuth: Bool,
        maxBytes: Int,
        timeoutInterval: TimeInterval = 12,
        resolveUpstream: @escaping @Sendable (String, Bool) -> AppleNetworkAddressPolicy.UpstreamResolution = { host, allowLan in
            AppleNetworkAddressPolicy.resolveUpstream(host: host, allowPrivateLan: allowLan)
        }
    ) async -> Data? {
        guard let url = request.url,
              isSafeImageUrl(url, attachMediaServerAuth: attachMediaServerAuth) else {
            return nil
        }
        let allowPrivateLan = allowPrivateLanForArtwork(url: url, attachMediaServerAuth: attachMediaServerAuth)
        return await ApplePinnedHttpFetcher.fetch(
            request: request,
            allowPrivateLan: allowPrivateLan,
            maxBytes: maxBytes,
            timeoutInterval: timeoutInterval,
            resolveUpstream: resolveUpstream
        )?.data
    }

    private static func normalizedOrigin(for urlString: String) -> String? {
        guard let u = URL(string: urlString.trimmingCharacters(in: .whitespacesAndNewlines)) else { return nil }
        return normalizedOrigin(for: u)
    }

    private static func normalizedOrigin(for url: URL) -> String? {
        guard let scheme = url.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              let host = url.host?.lowercased(),
              !host.isEmpty else { return nil }
        let port = url.port ?? (scheme == "https" ? 443 : 80)
        return "\(scheme)://\(host):\(port)"
    }
}

/// Authenticated image loader that attaches Jellyfin/Plex artwork authorization headers
/// strictly when the image URL matches the active server origin.
struct DialbirdAsyncImage<Placeholder: View>: View {
    let urlString: String
    var contentMode: ContentMode = .fill
    var attachMediaServerAuth: Bool = true
    /// F1/F2: Match decoded pixel budget to card shape so wide cards and banners stay sharp on Apple TV.
    var maxPixelSize: Int = 640
    @ViewBuilder let placeholder: () -> Placeholder

    @State private var loadedImage: UIImage?
    @State private var attemptedKey: String = ""

    var body: some View {
        let epochSnapshot = attachMediaServerAuth ? ApplePlexArtworkAuthStore.shared.currentEpoch : 0
        let taskKey = "\(attachMediaServerAuth)-\(epochSnapshot)-\(maxPixelSize)-\(urlString)"
        Group {
            if let loadedImage {
                let img = Image(uiImage: loadedImage).resizable()
                if contentMode == .fit {
                    img.scaledToFit()
                } else {
                    img.scaledToFill()
                }
            } else {
                placeholder()
            }
        }
        .task(id: taskKey) {
            await loadImageIfNeeded(taskKey: taskKey, expectedEpoch: epochSnapshot)
        }
    }

    private static var maxArtworkBytes: Int { 16 * 1024 * 1024 }

    private func loadImageIfNeeded(taskKey: String, expectedEpoch: UInt64) async {
        let trimmed = urlString.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
              let url = URL(string: trimmed),
              ApplePlexArtworkAuthStore.isSafeImageUrl(url, attachMediaServerAuth: attachMediaServerAuth) else {
            loadedImage = nil
            attemptedKey = ""
            return
        }
        if attemptedKey == taskKey && loadedImage != nil {
            return
        }

        let pixelCap = max(320, maxPixelSize)
        let cacheKey = "\(trimmed)#\(pixelCap)"
        if attachMediaServerAuth {
            if expectedEpoch != ApplePlexArtworkAuthStore.shared.currentEpoch {
                loadedImage = nil
                attemptedKey = ""
                return
            }
            if let cached = ApplePlexArtworkAuthStore.shared.cachedImage(forUrl: cacheKey, epoch: expectedEpoch) {
                loadedImage = cached
                attemptedKey = taskKey
                return
            }
        } else if let cached = ApplePlexArtworkAuthStore.shared.cachedPublicImage(forUrl: cacheKey) {
            loadedImage = cached
            attemptedKey = taskKey
            return
        }

        if attemptedKey != taskKey {
            loadedImage = nil
        }
        attemptedKey = taskKey

        var data: Data? = nil
        if !attachMediaServerAuth {
            let trimmedKey = trimmed
            data = await Task.detached(priority: .utility) {
                ApplePlexArtworkAuthStore.shared.readDiskCachedPublicLogoData(forUrl: trimmedKey)
            }.value
        }
        var fetchedFromNetwork = false
        if data == nil {
            var req = URLRequest(
                url: url,
                cachePolicy: attachMediaServerAuth ? .reloadIgnoringLocalCacheData : .returnCacheDataElseLoad,
                timeoutInterval: 12
            )
            if attachMediaServerAuth {
                if let auth = IptvHttpClient.Companion.shared.resolveJellyfinArtworkAuthHeader(allowedOriginUrl: trimmed),
                   !auth.isEmpty {
                    req.setValue(auth, forHTTPHeaderField: "Authorization")
                }
                if let plexAuth = ApplePlexArtworkAuthStore.shared.tokenHeader(for: url),
                   plexAuth.epoch == expectedEpoch {
                    req.setValue(plexAuth.token, forHTTPHeaderField: "X-Plex-Token")
                }
            }
            data = await ApplePlexArtworkAuthStore.fetchArtworkData(
                for: req,
                attachMediaServerAuth: attachMediaServerAuth,
                maxBytes: Self.maxArtworkBytes
            )
            fetchedFromNetwork = (data != nil)
        }
        guard let imageData = data, !Task.isCancelled else {
            return
        }
        if fetchedFromNetwork && !attachMediaServerAuth {
            ApplePlexArtworkAuthStore.shared.storeDiskCachedPublicLogoData(imageData, forUrl: trimmed)
        }
        // P63: Downsample oversized provider posters via ImageIO instead of decoding full-res bitmaps into memory.
        let decoded: UIImage? = await Task.detached(priority: .utility) {
            if let src = CGImageSourceCreateWithData(imageData as CFData, nil) {
                let opts: [CFString: Any] = [
                    kCGImageSourceCreateThumbnailFromImageAlways: true,
                    kCGImageSourceCreateThumbnailWithTransform: true,
                    kCGImageSourceShouldCacheImmediately: true,
                    kCGImageSourceThumbnailMaxPixelSize: pixelCap
                ]
                if let cg = CGImageSourceCreateThumbnailAtIndex(src, 0, opts as CFDictionary) {
                    return UIImage(cgImage: cg)
                }
            }
            guard let raw = UIImage(data: imageData) else { return nil }
            return raw.preparingForDisplay() ?? raw
        }.value
        guard !Task.isCancelled, let uiImg = decoded else {
            return
        }
        if attachMediaServerAuth {
            guard ApplePlexArtworkAuthStore.shared.currentEpoch == expectedEpoch else {
                loadedImage = nil
                return
            }
            ApplePlexArtworkAuthStore.shared.storeCachedImage(uiImg, forUrl: cacheKey, epoch: expectedEpoch)
        } else {
            ApplePlexArtworkAuthStore.shared.storeCachedPublicImage(uiImg, forUrl: cacheKey)
        }
        loadedImage = uiImg
    }
}

struct ChannelLogoBadge: View {
    @Environment(\.dialbirdTheme) private var theme
    let logoUrl: String
    let title: String
    var size: CGFloat = 36

    private var monogram: String {
        let letters = title.split(separator: " ").prefix(2).compactMap { $0.first }
        if !letters.isEmpty {
            return String(letters).uppercased()
        }
        return String(title.prefix(2)).uppercased()
    }

    var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 8, style: .continuous)
                .fill(theme.pillIdle)
            if !logoUrl.isEmpty, URL(string: logoUrl) != nil {
                DialbirdAsyncImage(urlString: logoUrl, contentMode: .fit, attachMediaServerAuth: false) {
                    Text(monogram)
                        .font(DialbirdTheme.font(size * 0.34, weight: .bold))
                        .foregroundStyle(theme.accentText)
                }
                .padding(4)
            } else {
                Text(monogram)
                    .font(DialbirdTheme.font(size * 0.34, weight: .bold))
                    .foregroundStyle(theme.accentText)
            }
        }
        .frame(width: size, height: size)
        .overlay(
            RoundedRectangle(cornerRadius: 8, style: .continuous)
                .strokeBorder(theme.cardDivider, lineWidth: 1)
        )
    }
}

struct QualityTagBadge: View {
    @Environment(\.dialbirdTheme) private var theme
    let heightPx: Int32
    let fpsTier: Int32

    var body: some View {
        let label = ChannelDirectoryPolicy.shared.formatQualityBadge(heightPx: heightPx, fpsTier: fpsTier)
        Text(label)
            .font(DialbirdTheme.font(10, weight: .bold))
            .padding(.horizontal, 6)
            .padding(.vertical, 2)
            .foregroundStyle(theme.accentText)
            .background(
                RoundedRectangle(cornerRadius: 5, style: .continuous)
                    .fill(theme.accent.opacity(0.16))
            )
    }
}
