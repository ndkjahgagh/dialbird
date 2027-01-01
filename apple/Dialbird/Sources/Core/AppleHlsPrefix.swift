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
    /// Matches both quoted (`URI="..."`) and unquoted (`URI=http://...`) attributes case-insensitively.
    private static let uriAttributeRegex = try? NSRegularExpression(
        pattern: #"(?i)\bURI\s*=\s*(?:"([^"]*)"|([^,\s]+))"#,
        options: []
    )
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

    private static func isPerEntryHlsTag(_ upperTrimmed: String) -> Bool {
        upperTrimmed.hasPrefix("#EXTINF:") ||
            upperTrimmed.hasPrefix("#EXT-X-STREAM-INF:") ||
            upperTrimmed.hasPrefix("#EXT-X-BYTERANGE:") ||
            upperTrimmed.hasPrefix("#EXT-X-PROGRAM-DATE-TIME:") ||
            upperTrimmed.hasPrefix("#EXT-X-BITRATE:") ||
            upperTrimmed.hasPrefix("#EXT-X-GAP") ||
            upperTrimmed.hasPrefix("#EXT-X-DISCONTINUITY")
    }

    /// Neutral HLS playlist line and `URI=` attribute walker shared by origin-bound proxy and
    /// Companion stream relay. Preserves caller-specific URI resolution semantics (e.g. relative
    /// pass-through vs origin-validated absolute resolution).
    static func rewritePlaylistLines(
        _ playlistText: String,
        stripBlockedEntries: Bool,
        rewriteUri: (String) -> String?
    ) -> String {
        let lineBreak = playlistText.contains("\r\n") ? "\r\n" : "\n"
        let lines = playlistText.replacingOccurrences(of: "\r\n", with: "\n").components(separatedBy: "\n")
        var outLines: [String] = []
        outLines.reserveCapacity(lines.count)
        var pendingEntryTagIndices: [Int] = []

        for rawLine in lines {
            let trimmed = rawLine.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.isEmpty {
                outLines.append("")
                continue
            }
            if trimmed.hasPrefix("#") {
                if let regex = uriAttributeRegex {
                    let nsLine = rawLine as NSString
                    let matches = regex.matches(in: rawLine, options: [], range: NSRange(location: 0, length: nsLine.length))
                    if !matches.isEmpty {
                        var rewrittenLine = rawLine
                        var blockedTag = false
                        for match in matches.reversed() {
                            guard match.numberOfRanges >= 3 else { continue }
                            let quotedRange = match.range(at: 1)
                            let unquotedRange = match.range(at: 2)
                            let uriRange = quotedRange.location != NSNotFound ? quotedRange : unquotedRange
                            guard uriRange.location != NSNotFound else { continue }
                            let rawUri = nsLine.substring(with: uriRange).trimmingCharacters(in: .whitespacesAndNewlines)
                            if let replacement = rewriteUri(rawUri) {
                                rewrittenLine = (rewrittenLine as NSString).replacingCharacters(
                                    in: uriRange,
                                    with: replacement
                                )
                            } else {
                                blockedTag = true
                                break
                            }
                        }
                        if blockedTag && stripBlockedEntries {
                            outLines.append("#EXT-X-COMMENT:blocked-unsafe-uri")
                        } else {
                            outLines.append(rewrittenLine)
                        }
                        continue
                    }
                }
                if stripBlockedEntries {
                    let upper = trimmed.uppercased()
                    if isPerEntryHlsTag(upper) {
                        pendingEntryTagIndices.append(outLines.count)
                    } else {
                        pendingEntryTagIndices.removeAll(keepingCapacity: true)
                    }
                }
                outLines.append(rawLine)
                continue
            }

            if let replacement = rewriteUri(trimmed) {
                outLines.append(replacement)
            } else if stripBlockedEntries {
                // Strip orphaned per-entry tags (#EXTINF, #EXT-X-STREAM-INF, etc.) bound to the blocked URI.
                for idx in pendingEntryTagIndices.reversed() where idx < outLines.count {
                    outLines.remove(at: idx)
                }
                outLines.append("#EXT-X-COMMENT:blocked-unsafe-uri")
            } else {
                outLines.append(rawLine)
            }
            pendingEntryTagIndices.removeAll(keepingCapacity: true)
        }
        return outLines.joined(separator: lineBreak)
    }
}
