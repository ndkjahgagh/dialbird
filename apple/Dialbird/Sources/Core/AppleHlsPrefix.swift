import Foundation

/// Classifies successful protected GET bodies before any headers or bytes reach the player.
struct AppleHlsPrefix {
    enum Kind: Equatable {
        case needMore
        case playlist
        case ordinary
        case ambiguous
    }

    static let maximumPrefixBytes = 512
    static let maximumPlaylistBytes = 4 * 1024 * 1024
    private static let marker = Array("#EXTM3U".utf8)
    private static let byteOrderMark: [UInt8] = [0xEF, 0xBB, 0xBF]
    private(set) var bytes = Data()

    mutating func observe(_ data: Data) -> Kind {
        bytes.append(contentsOf: data.prefix(Self.maximumPrefixBytes - bytes.count))
        var content = Array(bytes)[...]
        if content.starts(with: Self.byteOrderMark) {
            content = content.dropFirst(Self.byteOrderMark.count)
        } else if content.count < Self.byteOrderMark.count && Self.byteOrderMark.starts(with: content) {
            return .needMore
        }
        content = content.drop(while: { [0x09, 0x0A, 0x0D, 0x20].contains($0) })
        if content.starts(with: Self.marker) { return .playlist }
        if !Self.marker.starts(with: content) { return .ordinary }
        return bytes.count < Self.maximumPrefixBytes ? .needMore : .ambiguous
    }

    static func isAdvertised(contentType: String, finalUrl: URL) -> Bool {
        return contentType.lowercased().contains("mpegurl") ||
            ["m3u", "m3u8"].contains(finalUrl.pathExtension.lowercased())
    }

    static func isExplicitMediaType(_ contentType: String) -> Bool {
        let type = contentType.trimmingCharacters(in: .whitespaces).lowercased()
        return type.hasPrefix("video/") || type.hasPrefix("audio/")
    }

    struct ByteRange {
        let first: Int64
        let last: Int64
        let total: Int64?

        init?(_ header: String?) {
            guard let header = header?.trimmingCharacters(in: .whitespaces),
                  header.lowercased().hasPrefix("bytes ") else { return nil }
            let parts = header.dropFirst(6).split(separator: "/", omittingEmptySubsequences: false)
            guard parts.count == 2 else { return nil }
            let positions = parts[0].split(separator: "-", omittingEmptySubsequences: false)
            guard positions.count == 2,
                  let first = Self.decimal(positions[0]), let last = Self.decimal(positions[1]),
                  last >= first else { return nil }
            if parts[1] == "*" {
                total = nil
            } else if let length = Self.decimal(parts[1]), length > last {
                total = length
            } else {
                return nil
            }
            self.first = first
            self.last = last
        }

        private static func decimal(_ value: Substring) -> Int64? {
            guard value.utf8.allSatisfy({ (48...57).contains($0) }) else { return nil }
            return Int64(value)
        }
    }

    /// A partial playlist must not be passed directly to the player.
    static func canBuffer(expectedLength: Int64, status: Int, contentRange: String?) -> Bool {
        guard expectedLength <= Int64(maximumPlaylistBytes) else { return false }
        if status == 200 { return contentRange == nil }
        guard status == 206 else { return false }
        guard let range = ByteRange(contentRange), range.first == 0, let total = range.total else { return false }
        return total - range.last == 1 && total <= Int64(maximumPlaylistBytes)
            && (expectedLength == -1 || expectedLength == total)
    }
}
