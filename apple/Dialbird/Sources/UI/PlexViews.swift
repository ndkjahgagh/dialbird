import SwiftUI
import CoreImage
import DialbirdCore

/// One version of a title in the detail sheet, identified by the file it starts with.
struct PlexVersionOption: Identifiable, Equatable {
    let id: Int64
    let label: String
}

enum PlexBadgeHelper {
    static func routeTierLabelKey(_ tier: PlexRouteTier) -> String {
        switch tier {
        case .offline: return "plex_route_offline"
        case .lanSmb: return "plex_route_lan_smb"
        case .lanHttp: return "plex_route_lan"
        case .tailscale: return "plex_route_tailscale"
        case .wan: return "plex_route_wan"
        case .relay: return "plex_route_relay"
        default: return "plex_route_wan"
        }
    }

    static func playbackModeLabelKey(_ mode: PlexPlaybackMode) -> String {
        switch mode {
        case .auto: return "plex_mode_auto"
        case .forceDirectPlay: return "plex_mode_direct_play"
        case .forceDirectStream: return "plex_mode_direct_stream"
        case .controlledTranscode: return "plex_mode_transcode"
        default: return "plex_mode_auto"
        }
    }

    static func formatBadges(for item: PlexMediaItem) -> [String] {
        var badges: [String] = []
        func appendUnique(_ tag: String) {
            if !tag.isEmpty && !badges.contains(tag) {
                badges.append(tag)
            }
        }
        if !item.editionTitle.isEmpty {
            appendUnique(item.editionTitle)
        }
        guard let ver = item.primaryMedia else { return badges }
        if ver.height >= 2000 || ver.width >= 3800 {
            appendUnique("4K")
        } else if ver.height >= 1000 || ver.width >= 1900 {
            appendUnique("1080p")
        } else if ver.height >= 700 || ver.width >= 1200 {
            appendUnique("720p")
        }
        let streams = item.primaryPart?.streams ?? []
        if let vStream = streams.first(where: { $0.isVideo }) {
            if vStream.isDolbyVision {
                appendUnique("DV")
            } else if vStream.colorTransfer.caseInsensitiveCompare("smpte2084") == .orderedSame ||
                        vStream.colorSpace.caseInsensitiveCompare("bt2020nc") == .orderedSame {
                appendUnique("HDR10")
            }
        }
        let audioStream = streams.first(where: { $0.isAudio && $0.selected })
            ?? streams.first(where: { $0.isAudio })
        let audioCodec = (audioStream?.codec ?? ver.audioCodec).lowercased()
        let isDts = audioCodec.contains("dts") || audioCodec == "dca"
        let audioProfile = audioStream?.profile.lowercased() ?? ""
        if audioCodec.contains("truehd") {
            appendUnique("TrueHD")
        } else if isDts && (["ma", "hra"].contains(audioProfile) || audioCodec.contains("hd") || audioCodec.contains("ma") || audioCodec.contains("x")) {
            appendUnique("DTS-HD")
        } else if isDts {
            appendUnique("DTS")
        } else if audioCodec.contains("eac3") {
            appendUnique("EAC3")
        } else if audioCodec.contains("ac3") {
            appendUnique("AC3")
        } else if audioCodec.contains("aac") {
            appendUnique("AAC")
        }
        if streams.contains(where: { $0.isSubtitle && $0.isImageSubtitle }) {
            appendUnique("PGS")
        }
        if streams.contains(where: { $0.isSubtitle && $0.isAssSubtitle }) {
            appendUnique("ASS")
        }
        if ver.bitrateKbps >= 1_000 {
            let mbps = Double(ver.bitrateKbps) / 1_000.0
            let formatted = mbps >= 10.0 ? "\(Int(mbps)) Mbps" : String(format: "%.1f Mbps", mbps)
            appendUnique(formatted)
        }
        return badges
    }

    /// Empty unless the title has more than one playable version. `numbered` names a version by its position
    /// when its format alone does not tell it apart from the others.
    static func versionOptions(for item: PlexMediaItem, numbered: (Int) -> String) -> [PlexVersionOption] {
        let described: [(id: Int64, details: String)] = item.selectableVersions.compactMap { version -> (id: Int64, details: String)? in
            guard let partId = version.startPart?.id else { return nil }
            var tags = formatBadges(for: item.withSelectedVersion(partId: partId)).filter { $0 != item.editionTitle }
            // The format badges name no resolution below 720p.
            if version.height > 0 && version.height < 700 && version.width < 1200 {
                tags.insert("\(version.height)p", at: 0)
            }
            return (id: partId, details: tags.joined(separator: " · "))
        }
        return described.enumerated().map { index, entry in
            let isUnique = described.filter { $0.details == entry.details }.count == 1
            if entry.details.isEmpty {
                return PlexVersionOption(id: entry.id, label: numbered(index + 1))
            }
            let label = isUnique ? entry.details : "\(entry.details) · \(numbered(index + 1))"
            return PlexVersionOption(id: entry.id, label: label)
        }
    }

    static func artworkUrl(
        for item: PlexMediaItem,
        plex: PlexUiState,
        maxWidth: Int32 = 400,
        maxHeight: Int32 = 600,
        landscape: Bool = false
    ) -> String {
        let poster = !item.thumb.isEmpty ? item.thumb : (!item.parentThumb.isEmpty ? item.parentThumb : item.grandparentThumb)
        let rawPath: String
        if landscape {
            if item.type.caseInsensitiveCompare("episode") == .orderedSame {
                rawPath = !item.thumb.isEmpty ? item.thumb : (!item.art.isEmpty ? item.art : poster)
            } else {
                rawPath = !item.art.isEmpty ? item.art : poster
            }
        } else {
            rawPath = poster
        }
        guard !rawPath.isEmpty, !plex.activeBaseUrl.isEmpty else { return "" }
        return PlexClient.Companion.shared.buildImageUrl(
            baseUrl: plex.activeBaseUrl,
            thumbOrArtPath: rawPath,
            token: "",
            maxWidth: maxWidth,
            maxHeight: maxHeight
        )
    }

    static func isPlayableEpisode(_ item: PlexMediaItem) -> Bool {
        guard item.type.caseInsensitiveCompare("episode") == .orderedSame else { return false }
        guard let part = item.primaryPart else { return true }
        return part.accessible && part.exists
    }

    static func hasResumePosition(_ item: PlexMediaItem, thresholdPercent: Int32) -> Bool {
        item.viewOffsetMs >= 5_000 &&
            !UxPersonalizationAndDiagnosticsController.Companion.shared.hasReachedWatchedThreshold(
                positionMs: item.viewOffsetMs,
                durationMs: item.durationMs,
                thresholdPercent: thresholdPercent
            )
    }

    static func detailTarget(
        item: PlexMediaItem,
        children: [PlexMediaItem],
        continuing: [PlexMediaItem],
        thresholdPercent: Int32
    ) -> PlexMediaItem? {
        let isShow = item.type.caseInsensitiveCompare("show") == .orderedSame
        let isSeason = item.type.caseInsensitiveCompare("season") == .orderedSame
        if !isShow && !isSeason {
            if item.type.caseInsensitiveCompare("movie") == .orderedSame || isPlayableEpisode(item) {
                return item
            }
            return nil
        }
        let episodes = children.filter { isPlayableEpisode($0) }
        func isUnfinished(_ ep: PlexMediaItem) -> Bool {
            !ep.isWatched && !UxPersonalizationAndDiagnosticsController.Companion.shared.hasReachedWatchedThreshold(
                positionMs: ep.viewOffsetMs,
                durationMs: ep.durationMs,
                thresholdPercent: thresholdPercent
            )
        }
        let suggestions = continuing.filter {
            isPlayableEpisode($0) && !item.ratingKey.isEmpty &&
                (isShow ? $0.grandparentRatingKey : $0.parentRatingKey) == item.ratingKey
        }
        if episodes.isEmpty {
            return suggestions.first { ep in
                isShow && isUnfinished(ep) && children.contains {
                    $0.type.caseInsensitiveCompare("season") == .orderedSame && $0.ratingKey == ep.parentRatingKey
                }
            }
        }
        if let resumable = episodes.filter({ hasResumePosition($0, thresholdPercent: thresholdPercent) })
            .max(by: { $0.lastViewedAt < $1.lastViewedAt }) {
            return resumable
        }
        for suggested in suggestions {
            if let match = episodes.first(where: { $0.ratingKey == suggested.ratingKey && isUnfinished($0) }) {
                return match
            }
        }
        return episodes.first(where: { isUnfinished($0) }) ?? episodes.first
    }

    static func allowedHomeUsers(state st: MainUiState, plex: PlexUiState) -> [PlexHomeUser] {
        var seen = Set<String>()
        var out: [PlexHomeUser] = []
        for user in plex.homeUsers {
            guard st.allowsPlexHomeSwitchTo(targetUuid: user.uuid) else { continue }
            let key = user.uuid.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            if seen.insert(key).inserted {
                out.append(user)
            }
        }
        return out
    }

    static func isActiveHomeUser(_ user: PlexHomeUser, plex: PlexUiState) -> Bool {
        guard !plex.homeSessionLocked else { return false }
        let active = plex.activeHomeUserUuid.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !active.isEmpty else { return false }
        return user.uuid.trimmingCharacters(in: .whitespacesAndNewlines).caseInsensitiveCompare(active) == .orderedSame
    }

    static func downloadErrorKey(for download: VodDownloadEntity) -> String? {
        let detail = download.errorDetail.trimmingCharacters(in: .whitespacesAndNewlines)
        switch download.status {
        case VodDownloadEntity.companion.STATUS_FAILED:
            guard !detail.isEmpty else { return nil }
            switch detail {
            case VodDownloadManager.companion.ERR_WIFI_REQUIRED: return "vod_download_wifi"
            case VodDownloadManager.companion.ERR_QUOTA_EXCEEDED: return "vod_download_quota"
            case VodDownloadManager.companion.ERR_INSUFFICIENT_STORAGE: return "vod_download_storage"
            case VodDownloadManager.companion.ERR_PLEX_VERSION_MISSING: return "plex_download_version_missing"
            default: return "vod_download_failed"
            }
        case VodDownloadEntity.companion.STATUS_PAUSED:
            switch detail {
            case VodDownloadManager.companion.ERR_WIFI_REQUIRED: return "vod_download_wifi"
            case VodDownloadManager.companion.ERR_QUOTA_EXCEEDED: return "vod_download_quota"
            case VodDownloadManager.companion.ERR_INSUFFICIENT_STORAGE: return "vod_download_storage"
            default: return nil
            }
        default:
            return nil
        }
    }

    static func streamLabel(_ stream: PlexMediaStream) -> String {
        let primary = stream.extendedDisplayTitle.isEmpty ? stream.displayTitle : stream.extendedDisplayTitle
        if !primary.isEmpty { return primary }
        let lang = !stream.language.isEmpty
            ? stream.language
            : (!stream.languageCode.isEmpty ? stream.languageCode.uppercased() : "Track")
        let codec = stream.codec.uppercased()
        return codec.isEmpty ? lang : "\(lang) · \(codec)"
    }
}

struct PlexQuickSignInCard: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    var showManualSetupOption: Bool = true
    @State private var showManual = false
    @State private var manualUrl = ""
    @State private var manualToken = ""
    @State private var manualName = ""
    @State private var manualMachineId = ""
    @State private var manualBusy = false
    @State private var cachedQrImage: UIImage?
    @State private var cachedQrUrl = ""

    var body: some View {
        let plex = model.uiState.plex
        DialbirdSurfaceCard(padding: 18) {
            VStack(alignment: .leading, spacing: 14) {
                Text(model.loc("plex_sign_in_title"))
                    .font(DialbirdTheme.font(18, weight: .bold))
                    .foregroundStyle(theme.textPrimary)
                Text(model.loc("plex_sign_in_subtitle", plex.pinLinkUrl))
                    .font(DialbirdTheme.font(13))
                    .foregroundStyle(theme.textMuted)

                if plex.isConfigured {
                    let srvName = plex.serverName.isEmpty ? model.loc("plex_label") : plex.serverName
                    let userName = plex.username.isEmpty ? (plex.activeHomeUserTitle.isEmpty ? "Plex" : plex.activeHomeUserTitle) : plex.username
                    Text(model.loc("settings_plex_status_connected", srvName, userName))
                        .font(DialbirdTheme.font(13, weight: .semibold))
                        .foregroundStyle(theme.liveGreen)
                }

                if !plex.pinCode.isEmpty {
                    HStack(spacing: 16) {
                        if let qrImg = cachedQrImage, cachedQrUrl == plex.pinLinkUrl {
                            Image(uiImage: qrImg)
                                .interpolation(.none)
                                .resizable()
                                .scaledToFit()
                                .frame(width: 120, height: 120)
                                .padding(6)
                                .background(RoundedRectangle(cornerRadius: 10).fill(Color.white))
                        }
                        VStack(alignment: .leading, spacing: 6) {
                            Text(plex.pinCode)
                                .font(.system(size: 32, weight: .heavy, design: .monospaced))
                                .tracking(5)
                                .foregroundStyle(theme.accentText)
                            Text(model.loc("plex_pin_waiting", plex.pinLinkUrl))
                                .font(DialbirdTheme.font(12))
                                .foregroundStyle(theme.textMuted)
                            if !plex.pinExpiresAtText.isEmpty {
                                Text(model.loc("plex_pin_expires", plex.pinExpiresAtText))
                                    .font(DialbirdTheme.font(11))
                                    .foregroundStyle(theme.textSubtle)
                            }
                        }
                    }
                    .padding(14)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(RoundedRectangle(cornerRadius: 12).fill(theme.canvas.opacity(0.65)))
                    .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(theme.accent.opacity(0.4), lineWidth: 1))
                }

                if let err = plex.errorMessage, !err.isEmpty {
                    Text(err)
                        .font(DialbirdTheme.font(12, weight: .medium))
                        .foregroundStyle(theme.error)
                }

                HStack(spacing: 10) {
                    Button {
                        model.startPlexPinAuth()
                    } label: {
                        DialbirdPill(
                            title: model.loc("plex_get_pin_btn"),
                            isSelected: plex.pinCode.isEmpty,
                            icon: "qrcode"
                        )
                    }
                    .buttonStyle(.dialbirdPillFocus)
                    .disabled(plex.isBusy)

                    if plex.isSigningIn || !plex.pinCode.isEmpty {
                        Button(model.loc("common_cancel")) {
                            model.cancelPlexAuth()
                        }
                        .buttonStyle(.bordered)
                    }

                    if showManualSetupOption {
                        Button {
                            withAnimation { showManual.toggle() }
                        } label: {
                            DialbirdPill(title: model.loc("plex_manual_setup_toggle"), isSelected: showManual, icon: "server.rack")
                        }
                        .buttonStyle(.dialbirdPillFocus)
                    }
                }

                if showManualSetupOption && showManual {
                    VStack(alignment: .leading, spacing: 10) {
                        TextField(model.loc("plex_server_url_label"), text: $manualUrl)
                            .dialbirdTextFieldStyle()
                            .autocorrectionDisabled()
                        SecureField(model.loc("plex_token_label"), text: $manualToken)
                            .dialbirdTextFieldStyle()
                        TextField(model.loc("plex_server_name_label"), text: $manualName)
                            .dialbirdTextFieldStyle()
                            .autocorrectionDisabled()
                        TextField(model.loc("plex_machine_id_label"), text: $manualMachineId)
                            .dialbirdTextFieldStyle()
                            .autocorrectionDisabled()
                        Button(model.loc("plex_connect_manual_btn")) {
                            manualBusy = true
                            Task {
                                _ = await model.configurePlexServerManually(
                                    baseUrl: manualUrl.trimmingCharacters(in: .whitespacesAndNewlines),
                                    token: manualToken.trimmingCharacters(in: .whitespacesAndNewlines),
                                    serverName: manualName.trimmingCharacters(in: .whitespacesAndNewlines),
                                    machineId: manualMachineId.trimmingCharacters(in: .whitespacesAndNewlines)
                                )
                                manualBusy = false
                            }
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(theme.accent)
                        .disabled(manualBusy || manualUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || manualToken.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                    .padding(12)
                    .background(RoundedRectangle(cornerRadius: 10).fill(theme.canvas.opacity(0.55)))
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .onAppear {
            // Saving this form stores the address, and a relay address must never be stored.
            if manualUrl.isEmpty && plex.activeRouteTier != .relay {
                manualUrl = plex.activeBaseUrl
            }
            if manualName.isEmpty {
                manualName = plex.serverName
            }
            if manualMachineId.isEmpty {
                manualMachineId = plex.serverMachineId
            }
        }
        .task(id: plex.pinCode.isEmpty ? "" : plex.pinLinkUrl) {
            let linkUrl = plex.pinCode.isEmpty ? "" : plex.pinLinkUrl
            guard !linkUrl.isEmpty else {
                cachedQrImage = nil
                cachedQrUrl = ""
                return
            }
            if cachedQrUrl == linkUrl && cachedQrImage != nil {
                return
            }
            let rendered: UIImage? = await Task.detached(priority: .utility) {
                Self.renderQrCode(for: linkUrl, dimension: 140)
            }.value
            guard !Task.isCancelled else { return }
            cachedQrImage = rendered
            cachedQrUrl = linkUrl
        }
    }

    nonisolated private static func renderQrCode(for urlString: String, dimension: CGFloat) -> UIImage? {
        guard !urlString.isEmpty,
              let filter = CIFilter(name: "CIQRCodeGenerator") else {
            return nil
        }
        filter.setValue(Data(urlString.utf8), forKey: "inputMessage")
        filter.setValue("M", forKey: "inputCorrectionLevel")
        guard let output = filter.outputImage else { return nil }
        let scaleX = max(1.0, dimension / max(1.0, output.extent.width))
        let scaleY = max(1.0, dimension / max(1.0, output.extent.height))
        let scaled = output.transformed(by: CGAffineTransform(scaleX: scaleX, y: scaleY))
        guard let cgImg = DialbirdSharedCIContext.createCGImage(scaled, from: scaled.extent) else {
            return nil
        }
        return UIImage(cgImage: cgImg)
    }
}

struct PlexHomePinSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    let user: PlexHomeUser

    @State private var pin = ""
    @State private var errorMessage = ""
    @State private var busy = false

    var body: some View {
        NavigationStack {
            Form {
                Section(model.loc("plex_home_pin_title")) {
                    Text(model.loc("plex_home_pin_body", user.title))
                        .font(DialbirdTheme.font(13))
                        .foregroundStyle(.secondary)
                    SecureField(model.loc("plex_home_pin_hint"), text: $pin)
                        #if !os(tvOS)
                        .keyboardType(.numberPad)
                        #endif
                    if !errorMessage.isEmpty {
                        Text(errorMessage)
                            .font(DialbirdTheme.font(12))
                            .foregroundStyle(.red)
                    }
                    Button(model.loc("common_confirm")) {
                        submit()
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(busy || pin.count != 4)
                }
            }
            .navigationTitle(model.loc("plex_home_pin_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_cancel")) { dismiss() }
                }
            }
        }
    }

    private func submit() {
        busy = true
        errorMessage = ""
        Task {
            let ok = await model.switchPlexHomeUser(userUuid: user.uuid, pin: pin)
            busy = false
            if ok {
                dismiss()
            } else {
                errorMessage = model.loc("plex_err_home_switch_failed")
            }
        }
    }
}

struct PlexPosterCard: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    let item: PlexMediaItem
    let plex: PlexUiState
    var seriesFirst: Bool = false
    var landscape: Bool = false
    var isContinueWatching: Bool = false

    private var primaryTitle: String {
        if seriesFirst && item.type.caseInsensitiveCompare("episode") == .orderedSame {
            let series = item.grandparentTitle.trimmingCharacters(in: .whitespacesAndNewlines)
            if !series.isEmpty { return series }
        }
        return item.title
    }

    private var subtitleText: String {
        if item.type.caseInsensitiveCompare("collection") == .orderedSame {
            return model.loc("plex_collections")
        }
        if item.type.caseInsensitiveCompare("episode") == .orderedSame {
            var epTag = ""
            if let s = item.parentIndex?.intValue { epTag += "S\(s)" }
            if let e = item.index?.intValue { epTag += "E\(e)" }
            if seriesFirst {
                let series = item.grandparentTitle.trimmingCharacters(in: .whitespacesAndNewlines)
                let epTitle = (!series.isEmpty && !item.title.isEmpty && item.title != series) ? item.title : ""
                return [epTag, epTitle].filter { !$0.isEmpty }.joined(separator: " · ")
            }
            return [item.grandparentTitle, epTag].filter { !$0.isEmpty }.joined(separator: " · ")
        }
        return item.year.map { "\($0)" } ?? ""
    }

    private var progressFraction: Double {
        if item.durationMs > 0 && item.viewOffsetMs > 0 {
            return min(1.0, max(0.0, Double(item.viewOffsetMs) / Double(item.durationMs)))
        }
        return item.isWatched ? 1.0 : 0.0
    }

    var body: some View {
        let hideEpSpoiler = model.uiState.hideUnstartedEpisodeSpoilers
            && item.type.caseInsensitiveCompare("episode") == .orderedSame
            && !item.isWatched
            && item.viewOffsetMs <= 0
        let imageUrl: String = {
            if hideEpSpoiler {
                let fallback: String
                if landscape {
                    fallback = !item.grandparentArt.isEmpty ? item.grandparentArt : (!item.parentThumb.isEmpty ? item.parentThumb : item.grandparentThumb)
                } else {
                    fallback = !item.parentThumb.isEmpty ? item.parentThumb : (!item.grandparentThumb.isEmpty ? item.grandparentThumb : item.grandparentArt)
                }
                guard !fallback.isEmpty, !plex.activeBaseUrl.isEmpty else { return "" }
                return PlexClient.Companion.shared.buildImageUrl(
                    baseUrl: plex.activeBaseUrl,
                    thumbOrArtPath: fallback,
                    token: "",
                    maxWidth: landscape ? 1280 : 400,
                    maxHeight: landscape ? 720 : 600
                )
            }
            return PlexBadgeHelper.artworkUrl(for: item, plex: plex, maxWidth: landscape ? 1280 : 400, maxHeight: landscape ? 720 : 600, landscape: landscape)
        }()
        let ratingVal = item.audienceRating?.floatValue ?? item.rating?.floatValue ?? 0
        let isContainer = item.type.caseInsensitiveCompare("show") == .orderedSame
            || item.type.caseInsensitiveCompare("season") == .orderedSame
        let showNextUp = isContinueWatching
            && item.type.caseInsensitiveCompare("episode") == .orderedSame
            && !item.isWatched
            && item.viewOffsetMs <= 0
        DialbirdSurfaceCard(padding: 10) {
            VStack(alignment: .leading, spacing: 8) {
                ZStack(alignment: .topTrailing) {
                    ZStack(alignment: .bottom) {
                        RoundedRectangle(cornerRadius: 10)
                            .fill(theme.pillIdle)
                        if !imageUrl.isEmpty, URL(string: imageUrl) != nil {
                            DialbirdAsyncImage(urlString: imageUrl, contentMode: .fill, maxPixelSize: landscape ? 1280 : 640) {
                                Image(systemName: "film")
                                    .font(.system(size: 28))
                                    .foregroundStyle(theme.textSubtle)
                            }
                        } else {
                            Image(systemName: "film")
                                .font(.system(size: 28))
                                .foregroundStyle(theme.textSubtle)
                        }
                        if !item.isWatched && progressFraction > 0 && progressFraction < 1.0 {
                            ProgressView(value: progressFraction)
                                .tint(theme.accent)
                                .padding(6)
                        }
                    }
                    HStack {
                        if showNextUp {
                            Text(model.loc("vod_next_up_badge"))
                                .font(DialbirdTheme.font(10, weight: .bold))
                                .padding(.horizontal, 6)
                                .padding(.vertical, 3)
                                .background(Capsule().fill(Color.black.opacity(0.78)))
                                .foregroundStyle(.white)
                                .padding(6)
                        } else if isContainer && item.unwatchedCount > 0 {
                            Text(model.loc("plex_unwatched_count", Int64(item.unwatchedCount)))
                                .font(DialbirdTheme.font(10, weight: .bold))
                                .padding(.horizontal, 6)
                                .padding(.vertical, 3)
                                .background(Capsule().fill(Color.black.opacity(0.78)))
                                .foregroundStyle(.white)
                                .padding(6)
                        }
                        Spacer()
                        if item.isWatched {
                            Image(systemName: "checkmark.circle.fill")
                                .font(.system(size: 14, weight: .bold))
                                .foregroundStyle(theme.accent)
                                .padding(6)
                        } else if ratingVal > 0 {
                            Text(String(format: "★ %.1f", ratingVal))
                                .font(DialbirdTheme.font(10, weight: .bold))
                                .padding(.horizontal, 6)
                                .padding(.vertical, 3)
                                .background(Capsule().fill(Color.black.opacity(0.78)))
                                .foregroundStyle(.yellow)
                                .padding(6)
                        }
                    }
                }
                .frame(height: landscape ? 130 : 155)
                .clipShape(RoundedRectangle(cornerRadius: 10))

                Text(primaryTitle)
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                    .lineLimit(2)
                Text(subtitleText)
                    .font(DialbirdTheme.font(11))
                    .foregroundStyle(theme.textMuted)
                    .lineLimit(1)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }
}

struct PlexLibraryContentView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    @State private var searchDraft = ""
    @State private var showDownloadsOnly = false
    @State private var pendingPinUser: PlexHomeUser?
    @State private var activeCollectionRoute: String?
    @State private var activeCollectionTitle: String?

    private let playModeOrder: [PlexPlaybackMode] = [
        .auto,
        .forceDirectPlay,
        .forceDirectStream,
        .controlledTranscode,
    ]

    private func isPositiveDecimalKey(_ raw: String) -> Bool {
        guard !raw.isEmpty, raw.allSatisfy({ $0 >= "0" && $0 <= "9" }), let n = Int64(raw) else {
            return false
        }
        return n > 0
    }

    private func openPlexItem(_ item: PlexMediaItem, route: String?, searchQuery: String) {
        if item.type.caseInsensitiveCompare("collection") == .orderedSame {
            let origin = searchQuery.isEmpty ? route : nil
            if let memberRoute = PlexCollectionRoute.shared.members(origin: origin, ratingKey: item.ratingKey) {
                activeCollectionRoute = memberRoute
                activeCollectionTitle = item.title
            }
        }
        model.openPlexItemDetail(item)
    }

    private func navigatePlexSection(_ section: String?) {
        showDownloadsOnly = false
        searchDraft = ""
        if !model.uiState.plex.searchQuery.isEmpty {
            model.searchPlex("")
        }
        model.selectPlexSection(section)
    }

    var body: some View {
        let st = model.uiState
        let plex = st.plex
        let plexDownloads = st.vodDownloads.filter { $0.sourceId == "plex" }
        let route = plex.selectedSectionKey
        let sectionKey = PlexCollectionRoute.shared.section(key: route)
        let inCollections = PlexCollectionRoute.shared.isIndex(key: route) || PlexCollectionRoute.shared.isMembers(key: route)
        let watchingHome = plex.isConfigured &&
            route == nil &&
            !st.singlePlayer.isSinglePlayerOpen &&
            !plex.homeSessionLocked &&
            plex.detailItem == nil &&
            !showDownloadsOnly &&
            plex.searchQuery.isEmpty &&
            pendingPinUser == nil &&
            !plex.activeBaseUrl.isEmpty

        Group {
            if !plex.isConfigured {
                ScrollView {
                    PlexQuickSignInCard()
                        .padding(18)
                }
            } else {
                VStack(spacing: 10) {
                    connectedHeaderBar(plex: plex, route: route)
                    homeUsersBar(st: st, plex: plex)
                    if !plex.homeSessionLocked {
                        sectionPillsBar(plex: plex, route: route, sectionKey: sectionKey, inCollections: inCollections, downloadCount: plexDownloads.count)
                        if !showDownloadsOnly {
                            searchBar(plex: plex, route: route, inCollections: inCollections)
                        }
                    }

                    if let err = plex.errorMessage, !err.isEmpty {
                        Text(err)
                            .font(DialbirdTheme.font(12, weight: .medium))
                            .foregroundStyle(theme.error)
                            .padding(.horizontal, 18)
                    }

                    bodyContent(st: st, plex: plex, route: route, plexDownloads: plexDownloads)
                }
            }
        }
        .onChange(of: plex.sessionRevision) { _, _ in
            activeCollectionRoute = nil
            activeCollectionTitle = nil
        }
        .onChange(of: st.activeProfile.id) { _, _ in
            activeCollectionRoute = nil
            activeCollectionTitle = nil
        }
        .onChange(of: plex.homeSessionLocked) { _, locked in
            if locked {
                activeCollectionRoute = nil
                activeCollectionTitle = nil
            }
        }
        .task(id: "\(plex.isConfigured)-\(plex.activeHomeUserUuid)-\(plex.homeUsersHydrated)-\(plex.homeSessionLocked)") {
            if plex.isConfigured {
                if plex.homeUsers.isEmpty || !plex.homeUsersHydrated {
                    model.loadPlexHomeUsers()
                }
                if !plex.homeSessionLocked && plex.hubs.isEmpty && !plex.isLoadingHome {
                    model.loadPlexHomeHubs(forceRefresh: false)
                }
            }
        }
        .task(id: "\(watchingHome)-\(st.activeProfile.id)-\(plex.activeHomeUserUuid)-\(plex.serverMachineId)-\(plex.activeBaseUrl)") {
            if watchingHome {
                try? await model.store.observeVisiblePlexHome()
            }
        }
        .sheet(isPresented: Binding(
            get: { pendingPinUser != nil },
            set: { if !$0 { pendingPinUser = nil } }
        )) {
            if let user = pendingPinUser {
                PlexHomePinSheet(user: user)
            }
        }
    }

    @ViewBuilder
    private func connectedHeaderBar(plex: PlexUiState, route: String?) -> some View {
        let routeTitle: String = {
            if let tier = plex.activeRouteTier {
                return model.loc(
                    "plex_route_latency_badge",
                    model.loc(PlexBadgeHelper.routeTierLabelKey(tier)),
                    Int64(max(0, plex.activeRouteLatencyMs))
                )
            }
            return model.loc("plex_race_route_btn")
        }()
        let modeTitle = model.loc(
            "plex_play_mode_label",
            model.loc(PlexBadgeHelper.playbackModeLabelKey(plex.preferredPlaybackMode))
        )
        let headerTitle: String = {
            if activeCollectionRoute == route,
               plex.searchQuery.isEmpty,
               !showDownloadsOnly,
               let colTitle = activeCollectionTitle,
               !colTitle.isEmpty {
                return colTitle
            }
            return plex.serverName.isEmpty ? model.loc("plex_label") : plex.serverName
        }()

        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 10) {
                Text(headerTitle)
                    .font(DialbirdTheme.font(18, weight: .bold))
                    .foregroundStyle(theme.textPrimary)

                Button {
                    model.racePlexEndpoints(forceRefresh: true)
                } label: {
                    DialbirdPill(
                        title: routeTitle,
                        isSelected: plex.activeRouteTier == .lanSmb || plex.activeRouteTier == .lanHttp,
                        icon: plex.activeRouteTier == .lanSmb ? "externaldrive.connected.to.line.below.fill" : "network"
                    )
                }
                .buttonStyle(.dialbirdPillFocus)
                .disabled(plex.homeSessionLocked)

                Button {
                    let idx = playModeOrder.firstIndex(of: plex.preferredPlaybackMode) ?? 0
                    let next = playModeOrder[(idx + 1) % playModeOrder.count]
                    model.setPlexPreferredPlaybackMode(next)
                } label: {
                    DialbirdPill(
                        title: modeTitle,
                        isSelected: plex.preferredPlaybackMode != .auto,
                        icon: "play.square.stack"
                    )
                }
                .buttonStyle(.dialbirdPillFocus)
                .disabled(plex.homeSessionLocked)
            }
            .padding(.horizontal, 18)
            .padding(.top, 10)
        }
    }

    @ViewBuilder
    private func homeUsersBar(st: MainUiState, plex: PlexUiState) -> some View {
        let allowedUsers = PlexBadgeHelper.allowedHomeUsers(state: st, plex: plex)
        if allowedUsers.count > 1 || (plex.homeSessionLocked && !allowedUsers.isEmpty) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    Text(model.loc("plex_home_users_label"))
                        .font(DialbirdTheme.font(12, weight: .semibold))
                        .foregroundStyle(theme.textMuted)
                    ForEach(allowedUsers, id: \.uuid) { user in
                        let isActive = PlexBadgeHelper.isActiveHomeUser(user, plex: plex)
                        Button {
                            if user.protected {
                                pendingPinUser = user
                            } else {
                                Task { _ = await model.switchPlexHomeUser(userUuid: user.uuid, pin: nil) }
                            }
                        } label: {
                            DialbirdPill(
                                title: user.title,
                                isSelected: isActive,
                                icon: user.protected ? "lock.fill" : "person.fill"
                            )
                        }
                        .buttonStyle(.dialbirdPillFocus)
                    }
                }
                .padding(.horizontal, 18)
            }
        }
    }

    @ViewBuilder
    private func sectionPillsBar(
        plex: PlexUiState,
        route: String?,
        sectionKey: String?,
        inCollections: Bool,
        downloadCount: Int
    ) -> some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                Button {
                    navigatePlexSection(nil)
                } label: {
                    DialbirdPill(
                        title: model.loc("plex_tab_home"),
                        isSelected: !showDownloadsOnly && route == nil && plex.searchQuery.isEmpty
                    )
                }
                .buttonStyle(.dialbirdPillFocus)

                ForEach(plex.sections, id: \.key) { sec in
                    Button {
                        navigatePlexSection(sec.key)
                    } label: {
                        DialbirdPill(
                            title: sec.title,
                            isSelected: !showDownloadsOnly && route == sec.key && plex.searchQuery.isEmpty
                        )
                    }
                    .buttonStyle(.dialbirdPillFocus)

                    if sectionKey == sec.key,
                       !showDownloadsOnly,
                       plex.searchQuery.isEmpty,
                       isPositiveDecimalKey(sec.key) {
                        Button {
                            showDownloadsOnly = false
                            searchDraft = ""
                            if !plex.searchQuery.isEmpty {
                                model.searchPlex("")
                            }
                            model.openPlexCollections(sectionKey: sec.key)
                        } label: {
                            DialbirdPill(
                                title: model.loc("plex_collections"),
                                isSelected: inCollections,
                                icon: "square.stack.fill"
                            )
                        }
                        .buttonStyle(.dialbirdPillFocus)
                    }
                }

                Button {
                    showDownloadsOnly = true
                } label: {
                    let dlLabel = downloadCount > 0
                        ? "\(model.loc("plex_tab_downloads")) (\(downloadCount))"
                        : model.loc("plex_tab_downloads")
                    DialbirdPill(title: dlLabel, isSelected: showDownloadsOnly, icon: "arrow.down.circle")
                }
                .buttonStyle(.dialbirdPillFocus)
            }
            .padding(.horizontal, 18)
        }
    }

    @ViewBuilder
    private func searchBar(plex: PlexUiState, route: String?, inCollections: Bool) -> some View {
        HStack(spacing: 8) {
            if inCollections && plex.searchQuery.isEmpty {
                Button {
                    let parentRoute = PlexCollectionRoute.shared.parent(key: route)
                    navigatePlexSection(parentRoute)
                } label: {
                    DialbirdPill(title: model.loc("common_back"), icon: "chevron.left")
                }
                .buttonStyle(.dialbirdPillFocus)
            }

            TextField(model.loc("plex_search_placeholder"), text: $searchDraft)
                .dialbirdTextFieldStyle()
                .onSubmit { model.searchPlex(searchDraft) }

            Button {
                model.searchPlex(searchDraft)
            } label: {
                DialbirdPill(title: model.loc("plex_search_btn"), isSelected: !searchDraft.isEmpty, icon: "magnifyingglass")
            }
            .buttonStyle(.dialbirdPillFocus)

            if !plex.searchQuery.isEmpty || !searchDraft.isEmpty {
                Button(model.loc("common_clear")) {
                    searchDraft = ""
                    model.searchPlex("")
                }
                .buttonStyle(.bordered)
            }
        }
        .padding(.horizontal, 18)
    }

    @ViewBuilder
    private func bodyContent(st: MainUiState, plex: PlexUiState, route: String?, plexDownloads: [VodDownloadEntity]) -> some View {
        let cwHubId = model.container.plexContinueWatchingHubId
        let historyHubId = model.container.plexWatchHistoryHubId

        if plex.homeSessionLocked {
            Spacer()
            VStack(spacing: 12) {
                Image(systemName: "lock.fill")
                    .font(.system(size: 32))
                    .foregroundStyle(theme.accent)
                Text(model.loc("plex_home_users_label"))
                    .font(DialbirdTheme.font(15, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                Text(model.loc("plex_downloads_unlock_hint"))
                    .font(DialbirdTheme.font(12))
                    .foregroundStyle(theme.textMuted)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 24)
                let allowedUsers = PlexBadgeHelper.allowedHomeUsers(state: st, plex: plex)
                if allowedUsers.isEmpty {
                    Button(model.loc("settings_plex_switch_user_btn")) {
                        model.loadPlexHomeUsers()
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(theme.accent)
                } else {
                    Button(model.loc("settings_plex_switch_user_btn")) {
                        if let target = allowedUsers.first(where: { $0.protected }) ?? allowedUsers.first {
                            if target.protected {
                                pendingPinUser = target
                            } else {
                                Task { _ = await model.switchPlexHomeUser(userUuid: target.uuid, pin: nil) }
                            }
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(theme.accent)
                }
            }
            .frame(maxWidth: .infinity)
            Spacer()
        } else if showDownloadsOnly {
            VStack(alignment: .leading, spacing: 10) {
                if AppleVodDownloadManager.isTvCacheOnly {
                    Text(model.loc("vod_downloads_tvos_cache_warning"))
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(theme.warning)
                        .padding(.horizontal, 18)
                        .padding(.top, 10)
                }
                if plexDownloads.isEmpty {
                    Spacer()
                    Text(model.loc("vod_no_items_found"))
                        .font(DialbirdTheme.font(14))
                        .foregroundStyle(theme.textMuted)
                        .frame(maxWidth: .infinity)
                    Spacer()
                } else {
                    ScrollView {
                        LazyVGrid(columns: [GridItem(.adaptive(minimum: 250), spacing: 12)], spacing: 12) {
                            ForEach(plexDownloads, id: \.downloadId) { dl in
                                PlexOfflineDownloadRowCard(download: dl, isMutationRestricted: st.isMutationRestricted)
                            }
                        }
                        .padding(18)
                    }
                }
            }
        } else if (plex.isLoadingHome && plex.hubs.isEmpty && route == nil && plex.searchQuery.isEmpty)
            || (plex.isLoadingItems && plex.searchResults.isEmpty && !plex.searchQuery.isEmpty)
            || (plex.isLoadingItems && plex.sectionItems.isEmpty && route != nil && plex.searchQuery.isEmpty) {
            Spacer()
            ProgressView()
            Spacer()
        } else if !plex.searchQuery.isEmpty {
            itemsGrid(items: plex.searchResults, plex: plex, route: nil, hasMore: false) {}
        } else if let secKey = route {
            itemsGrid(items: plex.sectionItems, plex: plex, route: secKey, hasMore: plex.sectionHasMore) {
                model.loadPlexSectionItems(sectionKey: secKey, offset: Int(plex.sectionNextOffset))
            }
        } else if plex.hubs.isEmpty {
            Spacer()
            Text(model.loc("plex_empty_hubs"))
                .font(DialbirdTheme.font(14))
                .foregroundStyle(theme.textMuted)
            Spacer()
        } else {
            let uniqueHubs: [(key: String, hub: PlexHub)] = {
                var seen = Set<String>()
                var out: [(String, PlexHub)] = []
                for hub in plex.hubs where !hub.items.isEmpty {
                    let isActivity = (hub.hubIdentifier == cwHubId || hub.hubIdentifier == historyHubId)
                    let shelfKey = isActivity ? hub.hubIdentifier : "library:\(hub.hubIdentifier.count):\(hub.hubIdentifier):\(hub.title)"
                    if seen.insert(shelfKey).inserted {
                        out.append((shelfKey, hub))
                    }
                }
                return out
            }()
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 20) {
                    ForEach(uniqueHubs, id: \.key) { entry in
                        let hub = entry.hub
                        let isActivity = (hub.hubIdentifier == cwHubId || hub.hubIdentifier == historyHubId)
                        let hubTitle: String = {
                            if hub.hubIdentifier == cwHubId { return model.loc("vod_continue_watching") }
                            if hub.hubIdentifier == historyHubId { return model.loc("plex_watch_history") }
                            return hub.title
                        }()
                        let uniqueItems: [PlexMediaItem] = {
                            var seen = Set<String>()
                            return hub.items.filter { seen.insert($0.ratingKey).inserted }
                        }()
                        VStack(alignment: .leading, spacing: 10) {
                            Text(hubTitle)
                                .font(DialbirdTheme.font(17, weight: .bold))
                                .foregroundStyle(theme.textPrimary)
                                .padding(.horizontal, 18)
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 12) {
                                    ForEach(uniqueItems, id: \.ratingKey) { item in
                                        Button {
                                            openPlexItem(item, route: route, searchQuery: plex.searchQuery)
                                        } label: {
                                            PlexPosterCard(item: item, plex: plex, seriesFirst: isActivity, landscape: hub.hubIdentifier == cwHubId, isContinueWatching: hub.hubIdentifier == cwHubId)
                                                .frame(width: hub.hubIdentifier == cwHubId ? (st.isTvDevice ? 240 : 210) : (st.isTvDevice ? 165 : 140))
                                        }
                                        .buttonStyle(.dialbirdFocus)
                                    }
                                }
                                .padding(.horizontal, 18)
                            }
                        }
                    }
                }
                .padding(.vertical, 12)
            }
        }
    }

    @ViewBuilder
    private func itemsGrid(items: [PlexMediaItem], plex: PlexUiState, route: String?, hasMore: Bool, onLoadMore: @escaping () -> Void) -> some View {
        let visibleItems: [PlexMediaItem] = {
            var seen = Set<String>()
            return items.filter { seen.insert($0.ratingKey).inserted }
        }()
        if visibleItems.isEmpty && !hasMore {
            Spacer()
            if plex.isLoadingItems {
                ProgressView()
            } else if plex.errorMessage != nil && route != nil {
                Button(model.loc("common_retry"), action: onLoadMore)
                    .buttonStyle(.borderedProminent)
                    .tint(theme.accent)
            } else {
                let emptyKey = PlexCollectionRoute.shared.isIndex(key: route) ? "plex_no_collections" : "vod_no_items_found"
                Text(model.loc(emptyKey))
                    .font(DialbirdTheme.font(14))
                    .foregroundStyle(theme.textMuted)
            }
            Spacer()
        } else {
            ScrollView {
                LazyVGrid(columns: [GridItem(.adaptive(minimum: 155), spacing: 12)], spacing: 12) {
                    ForEach(visibleItems, id: \.ratingKey) { item in
                        Button {
                            openPlexItem(item, route: route, searchQuery: plex.searchQuery)
                        } label: {
                            PlexPosterCard(item: item, plex: plex)
                        }
                        .buttonStyle(.dialbirdFocus)
                    }
                }
                .padding(18)

                if hasMore {
                    Button(model.loc(plex.isLoadingItems ? "common_loading" : (plex.errorMessage != nil ? "common_retry" : "plex_load_more")), action: onLoadMore)
                        .buttonStyle(.bordered)
                        .disabled(plex.isLoadingItems)
                        .padding(.bottom, 18)
                }
            }
        }
    }
}

struct PlexOfflineDownloadRowCard: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    let download: VodDownloadEntity
    let isMutationRestricted: Bool
    @State private var pendingDelete: VodDownloadEntity?

    var body: some View {
        let isCompleted = download.status == VodDownloadEntity.companion.STATUS_COMPLETED
        let isFailed = download.status == VodDownloadEntity.companion.STATUS_FAILED
        let isActive = download.status == VodDownloadEntity.companion.STATUS_DOWNLOADING
            || download.status == VodDownloadEntity.companion.STATUS_QUEUED
        let modeLabel: String = {
            switch download.downloadMode {
            case "TRANSCODED_1080P_8M": return model.loc("plex_download_qsv_1080p")
            case "TRANSCODED_720P_4M": return model.loc("plex_download_qsv_720p")
            case "TRANSCODED_480P_2M": return model.loc("plex_download_480p")
            default: return model.loc("plex_download_original")
            }
        }()
        let statusLabel = OfflineDownloadPresentation.statusKey(download.status).map { model.loc($0) } ?? download.status
        let bytesStr = ByteCountFormatter.string(fromByteCount: download.bytesDownloaded, countStyle: .file)
        let totalStr = download.totalBytes > 0
            ? ByteCountFormatter.string(fromByteCount: download.totalBytes, countStyle: .file)
            : ""

        DialbirdSurfaceCard(padding: 12) {
            VStack(alignment: .leading, spacing: 6) {
                HStack {
                    Text(download.title)
                        .font(DialbirdTheme.font(13, weight: .semibold))
                        .foregroundStyle(theme.textPrimary)
                        .lineLimit(1)
                    Spacer()
                    Text(statusLabel)
                        .font(DialbirdTheme.font(10, weight: .bold))
                        .foregroundStyle(isFailed ? theme.error : theme.accentText)
                }
                Text(modeLabel)
                    .font(DialbirdTheme.font(10))
                    .foregroundStyle(theme.textMuted)
                if download.totalBytes > 0 && !isCompleted {
                    ProgressView(value: Double(min(download.bytesDownloaded, download.totalBytes)), total: Double(download.totalBytes))
                        .tint(theme.accent)
                }
                Text(totalStr.isEmpty ? bytesStr : "\(bytesStr) / \(totalStr)")
                    .font(DialbirdTheme.font(11))
                    .foregroundStyle(theme.textMuted)
                if let errKey = PlexBadgeHelper.downloadErrorKey(for: download) {
                    Text(model.loc(errKey))
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(download.status == VodDownloadEntity.companion.STATUS_PAUSED ? theme.warning : theme.error)
                        .lineLimit(2)
                }
                HStack(spacing: 8) {
                    if isCompleted {
                        Button(model.loc("vod_play_offline_btn")) {
                            model.playOfflineDownload(downloadId: download.downloadId)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(theme.accent)
                    } else if isActive {
                        Button(model.loc("vod_download_pause_btn")) {
                            model.pauseVodDownload(downloadId: download.downloadId)
                        }
                        .buttonStyle(.bordered)
                    } else {
                        Button(model.loc(isFailed ? "common_retry" : "common_resume")) {
                            model.resumeVodDownload(downloadId: download.downloadId)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(theme.accent)
                    }
                    if !isMutationRestricted {
                        Button(model.loc("common_delete"), role: .destructive) {
                            pendingDelete = download
                        }
                        .buttonStyle(.bordered)
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .offlineDownloadDeleteAlert(pending: $pendingDelete)
    }
}

struct PlexDetailSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme
    let item: PlexMediaItem

    @State private var selectedAudioId: Int64?
    @State private var selectedSubId: Int64?
    @State private var automaticSubtitleTarget: String?
    @State private var selectedMode: PlexPlaybackMode = .auto
    @State private var initializedTargetKey = ""
    @State private var planningDownloadKeys: Set<String> = []
    /// Chosen versions by title. An episode's choice changes nothing in `uiState`, so this redraws the sheet.
    @State private var chosenVersions: [String: Int64] = [:]
    @State private var confirmMarkWatched: (item: PlexMediaItem, watched: Bool)?
    @State private var markWatchedBusy = false

    /// A reload marks the server's default version again, so the viewer's choice is applied on top of it.
    private func applyingChosenVersion(_ target: PlexMediaItem?) -> PlexMediaItem? {
        guard let target else { return nil }
        guard let partId = chosenVersions[target.ratingKey] ?? model.selectedPlexPartId(ratingKey: target.ratingKey) else {
            return target
        }
        return target.withSelectedVersion(partId: partId)
    }

    var body: some View {
        let st = model.uiState
        let plex = st.plex
        let isShowOrSeason = item.type.caseInsensitiveCompare("show") == .orderedSame
            || item.type.caseInsensitiveCompare("season") == .orderedSame
        let children = plex.detailChildren
        let cwHubId = model.container.plexContinueWatchingHubId
        let continuing = plex.hubs.first(where: { $0.hubIdentifier == cwHubId })?.items ?? []
        let resolvedTarget = PlexBadgeHelper.detailTarget(
            item: item,
            children: children,
            continuing: continuing,
            thresholdPercent: st.watchedThresholdPercent
        )
        let playableTarget = applyingChosenVersion(resolvedTarget)
        let streams = playableTarget?.primaryPart?.streams ?? []
        let audioStreams = streams.filter { $0.isAudio }
        let subtitleStreams = streams.filter { $0.isSubtitle }
        let badges = playableTarget.map { PlexBadgeHelper.formatBadges(for: $0) } ?? PlexBadgeHelper.formatBadges(for: item)

        let seriesKey: String = {
            if item.type.caseInsensitiveCompare("show") == .orderedSame { return item.ratingKey }
            if !item.grandparentRatingKey.isEmpty { return item.grandparentRatingKey }
            if !item.parentRatingKey.isEmpty && item.type.caseInsensitiveCompare("season") == .orderedSame { return item.parentRatingKey }
            return ""
        }()
        let seriesTitle: String = {
            if item.type.caseInsensitiveCompare("show") == .orderedSame { return item.title }
            if !item.grandparentTitle.isEmpty { return item.grandparentTitle }
            if !item.parentTitle.isEmpty && item.type.caseInsensitiveCompare("season") == .orderedSame { return item.parentTitle }
            return item.title
        }()
        let existingRule = seriesKey.isEmpty ? nil : plex.smartRules.first {
            $0.seriesRatingKey == seriesKey && (plex.serverMachineId.isEmpty || $0.serverMachineId == plex.serverMachineId)
        }

        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    if let toast = model.toastState { Text(toast.message).accessibilityAddTraits(.isStaticText) }
                    HStack(alignment: .top, spacing: 14) {
                        PlexPosterCard(item: item, plex: plex)
                            .frame(width: 130)
                        VStack(alignment: .leading, spacing: 8) {
                            Text(item.title)
                                .font(DialbirdTheme.font(20, weight: .bold))
                            let metaParts = [
                                item.year.map { "\($0)" },
                                item.contentRating.isEmpty ? nil : item.contentRating,
                                item.durationMs >= 60_000 ? "\(item.durationMs / 60_000)m" : nil,
                            ].compactMap { $0 }
                            if !metaParts.isEmpty {
                                Text(metaParts.joined(separator: " · "))
                                    .font(DialbirdTheme.font(13))
                                    .foregroundStyle(.secondary)
                            }
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 6) {
                                    if let tier = plex.activeRouteTier {
                                        DialbirdPill(title: model.loc(PlexBadgeHelper.routeTierLabelKey(tier)), isSelected: tier == .lanSmb)
                                    }
                                    ForEach(badges, id: \.self) { badge in
                                        Text(badge)
                                            .font(DialbirdTheme.font(10, weight: .bold))
                                            .padding(.horizontal, 8)
                                            .padding(.vertical, 4)
                                            .background(Capsule().fill(theme.accent.opacity(0.16)))
                                            .foregroundStyle(theme.accentText)
                                    }
                                }
                            }
                            let hideHeaderSummary = st.hideUnstartedEpisodeSpoilers
                                && item.type.caseInsensitiveCompare("episode") == .orderedSame
                                && !item.isWatched
                                && item.viewOffsetMs <= 0
                            if hideHeaderSummary {
                                Text(model.loc("vod_episode_spoiler_hidden"))
                                    .font(DialbirdTheme.font(13))
                                    .foregroundStyle(.secondary)
                            } else if !item.summary.isEmpty {
                                Text(item.summary)
                                    .font(DialbirdTheme.font(13))
                                    .foregroundStyle(.secondary)
                                    .lineLimit(5)
                            }
                        }
                    }

                    if plex.isLoadingDetail {
                        ProgressView().frame(maxWidth: .infinity)
                    }

                    if let target = playableTarget {
                        let hasResume = PlexBadgeHelper.hasResumePosition(target, thresholdPercent: st.watchedThresholdPercent)
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                Button(hasResume ? model.loc("common_resume") : model.loc("common_play")) {
                                    let idx = children.firstIndex(where: { $0.ratingKey == target.ratingKey })
                                    let nextEp = idx.flatMap { ($0 + 1 < children.count) ? children[$0 + 1] : nil }
                                    model.dismissPlexDetail()
                                    model.openPlexPlayback(
                                        item: target,
                                        nextEpisode: nextEp,
                                        episodeQueue: children,
                                        startOver: false,
                                        modeOverride: selectedMode,
                                        selectedAudioStreamId: selectedAudioId,
                                        selectedSubtitleStreamId: selectedSubId,
                                        automaticSubtitles: automaticSubtitleTarget == target.ratingKey
                                    )
                                }
                                .buttonStyle(.borderedProminent)
                                .tint(theme.accent)

                                if hasResume {
                                    Button(model.loc("player_start_over")) {
                                        let idx = children.firstIndex(where: { $0.ratingKey == target.ratingKey })
                                        let nextEp = idx.flatMap { ($0 + 1 < children.count) ? children[$0 + 1] : nil }
                                        model.dismissPlexDetail()
                                        model.openPlexPlayback(
                                            item: target,
                                            nextEpisode: nextEp,
                                            episodeQueue: children,
                                            startOver: true,
                                            modeOverride: selectedMode,
                                            selectedAudioStreamId: selectedAudioId,
                                            selectedSubtitleStreamId: selectedSubId,
                                            automaticSubtitles: automaticSubtitleTarget == target.ratingKey
                                        )
                                    }
                                    .buttonStyle(.bordered)
                                }

                                ForEach([PlexPlaybackMode.auto, .forceDirectPlay, .forceDirectStream, .controlledTranscode], id: \.self) { mode in
                                    Button {
                                        selectedMode = mode
                                    } label: {
                                        DialbirdPill(title: model.loc(PlexBadgeHelper.playbackModeLabelKey(mode)), isSelected: selectedMode == mode)
                                    }
                                    .buttonStyle(.dialbirdPillFocus)
                                }
                            }
                        }

                        versionPicker(target)

                        if !audioStreams.isEmpty {
                            VStack(alignment: .leading, spacing: 6) {
                                Text(model.loc("plex_audio_tracks_title"))
                                    .font(DialbirdTheme.font(13, weight: .semibold))
                                ScrollView(.horizontal, showsIndicators: false) {
                                    HStack(spacing: 6) {
                                        ForEach(audioStreams, id: \.id) { stream in
                                            Button {
                                                selectedAudioId = stream.id
                                                if let partId = target.primaryPart?.id {
                                                    Task {
                                                        _ = await model.persistSelectedPartStreams(
                                                            partId: partId,
                                                            audioStreamId: stream.id,
                                                            subtitleStreamId: selectedSubId
                                                        )
                                                    }
                                                }
                                            } label: {
                                                DialbirdPill(title: PlexBadgeHelper.streamLabel(stream), isSelected: selectedAudioId == stream.id)
                                            }
                                            .buttonStyle(.dialbirdPillFocus)
                                        }
                                    }
                                }
                            }
                        }

                        if !subtitleStreams.isEmpty {
                            VStack(alignment: .leading, spacing: 6) {
                                Text(model.loc("plex_subtitle_tracks_title"))
                                    .font(DialbirdTheme.font(13, weight: .semibold))
                                ScrollView(.horizontal, showsIndicators: false) {
                                    HStack(spacing: 6) {
                                        Button {
                                            selectedSubId = nil
                                            automaticSubtitleTarget = target.ratingKey
                                        } label: {
                                            DialbirdPill(title: model.loc("common_auto"), isSelected: selectedSubId == nil)
                                        }
                                        .buttonStyle(.dialbirdPillFocus)

                                        Button {
                                            selectedSubId = 0
                                            automaticSubtitleTarget = nil
                                            if let partId = target.primaryPart?.id {
                                                Task {
                                                    _ = await model.persistSelectedPartStreams(
                                                        partId: partId,
                                                        audioStreamId: selectedAudioId,
                                                        subtitleStreamId: 0
                                                    )
                                                }
                                            }
                                        } label: {
                                            DialbirdPill(title: model.loc("plex_subtitles_off"), isSelected: selectedSubId == 0)
                                        }
                                        .buttonStyle(.dialbirdPillFocus)

                                        ForEach(subtitleStreams, id: \.id) { stream in
                                            let baseLabel = PlexBadgeHelper.streamLabel(stream)
                                            let forcedWord = model.loc("plex_track_forced")
                                            let decoratedLabel = [
                                                baseLabel,
                                                (stream.forced && !baseLabel.localizedCaseInsensitiveContains(forcedWord)) ? forcedWord : nil,
                                                (stream.hearingImpaired && !baseLabel.localizedCaseInsensitiveContains("SDH")) ? "SDH" : nil,
                                            ].compactMap { $0 }.joined(separator: " · ")
                                            Button {
                                                selectedSubId = stream.id
                                                automaticSubtitleTarget = nil
                                                if let partId = target.primaryPart?.id {
                                                    Task {
                                                        _ = await model.persistSelectedPartStreams(
                                                            partId: partId,
                                                            audioStreamId: selectedAudioId,
                                                            subtitleStreamId: stream.id
                                                        )
                                                    }
                                                }
                                            } label: {
                                                DialbirdPill(title: decoratedLabel, isSelected: selectedSubId == stream.id)
                                            }
                                            .buttonStyle(.dialbirdPillFocus)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // B5: Mark as watched / unwatched outside playableTarget block so shows/seasons work too.
                    if !st.isMutationRestricted && !plex.homeSessionLocked {
                        let currentItem = (plex.detailItem?.ratingKey == item.ratingKey ? plex.detailItem : nil) ?? item
                        let targetWatched = !currentItem.isWatched
                        let needsRuleConfirm = targetWatched && existingRule?.enabled == true && existingRule?.autoDeleteWatchedAndSynced == true
                        HStack(spacing: 8) {
                            Button {
                                if isShowOrSeason || needsRuleConfirm {
                                    confirmMarkWatched = (item: currentItem, watched: targetWatched)
                                } else {
                                    markWatchedBusy = true
                                    Task {
                                        let ok = (try? await model.store.setPlexItemWatched(item: currentItem, watched: targetWatched))?.boolValue == true
                                        markWatchedBusy = false
                                        if !ok {
                                            model.store.showToast(msg: model.loc("vod_mark_watched_failed"), action: nil)
                                        }
                                    }
                                }
                            } label: {
                                DialbirdPill(
                                    title: model.loc(targetWatched ? "vod_mark_watched" : "vod_mark_unwatched"),
                                    isSelected: currentItem.isWatched,
                                    icon: targetWatched ? "checkmark.circle" : "circle"
                                )
                            }
                            .buttonStyle(.dialbirdPillFocus)
                            .disabled(markWatchedBusy)

                            if isShowOrSeason && currentItem.unwatchedCount > 0 {
                                Text(model.loc("plex_unwatched_count", Int64(currentItem.unwatchedCount)))
                                    .font(DialbirdTheme.font(12, weight: .semibold))
                                    .foregroundStyle(theme.accentText)
                            }
                        }
                    }

                    // Offline Download & Smart Keep Next N
                    let canDownloadTarget = playableTarget.flatMap { target -> PlexMediaItem? in
                        guard !st.isMutationRestricted,
                              (target.primaryMedia?.parts.count ?? 1) <= 1,
                              OfflineDownloadPolicy.shared.allowsEnqueue(
                                  categoryName: target.librarySectionTitle,
                                  contentRating: target.contentRating,
                                  state: st
                              ) else { return nil }
                        return target
                    }
                    let canManageRule = !st.isMutationRestricted &&
                        !seriesKey.isEmpty &&
                        !plex.serverMachineId.isEmpty &&
                        OfflineDownloadPolicy.shared.allowsEnqueue(
                            categoryName: item.librarySectionTitle,
                            contentRating: item.contentRating,
                            state: st
                        )
                    if canDownloadTarget != nil || canManageRule {
                        let modes = canDownloadTarget.map {
                            PlexDownloadSizing.shared.selectableModes(
                                item: $0,
                                part: $0.primaryPart,
                                canDirectPlayOriginal: true
                            )
                        } ?? []
                        VStack(alignment: .leading, spacing: 6) {
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 8) {
                                    if let target = canDownloadTarget {
                                        ForEach(modes, id: \.self) { mode in
                                            let baseTitle: String = {
                                                switch mode {
                                                case .transcoded1080p8m: return model.loc("plex_download_qsv_1080p")
                                                case .transcoded720p4m: return model.loc("plex_download_qsv_720p")
                                                case .transcoded480p2m: return model.loc("plex_download_480p")
                                                default: return model.loc("plex_download_original")
                                                }
                                            }()
                                            let estBytes = PlexDownloadSizing.shared.estimateDownloadBytes(
                                                item: target,
                                                part: target.primaryPart,
                                                mode: mode,
                                                conservativeFloorForRules: false
                                            )
                                            let pillText = estBytes > 0
                                                ? model.loc("plex_download_estimated_size", baseTitle, ByteCountFormatter.string(fromByteCount: estBytes, countStyle: .file))
                                                : baseTitle
                                            downloadControl(target, mode: mode, state: st) {
                                                Text(pillText)
                                            }
                                        }
                                    }
                                    if canManageRule {
                                        let ruleActive = existingRule?.enabled == true
                                        Button {
                                            Task {
                                                if ruleActive {
                                                    await model.deletePlexSmartRule(serverMachineId: plex.serverMachineId, seriesRatingKey: seriesKey)
                                                } else {
                                                    let rule = PlexDownloadRuleEntity(
                                                        profileId: st.activeProfile.id,
                                                        serverMachineId: plex.serverMachineId,
                                                        seriesRatingKey: seriesKey,
                                                        seriesTitle: seriesTitle,
                                                        keepNextUnwatchedCount: 3,
                                                        autoDeleteWatchedAndSynced: true,
                                                        wifiOnly: true,
                                                        downloadMode: PlexDownloadMode.original.name,
                                                        enabled: true,
                                                        updatedAtEpochMs: Int64(Date().timeIntervalSince1970 * 1000)
                                                    )
                                                    await model.upsertPlexSmartRule(rule)
                                                }
                                            }
                                        } label: {
                                            let label = ruleActive
                                                ? model.loc("plex_smart_rule_active", Int64(existingRule?.keepNextUnwatchedCount ?? 3))
                                                : model.loc("plex_smart_rule_next_n")
                                            DialbirdPill(title: label, isSelected: ruleActive, icon: "arrow.down.to.line")
                                        }
                                        .buttonStyle(.dialbirdPillFocus)
                                    }
                                }
                            }
                            if modes.contains(where: { $0 != .original }) {
                                Text(model.loc("plex_download_conversion_warning"))
                                    .font(DialbirdTheme.font(11))
                                    .foregroundStyle(.secondary)
                            }
                        }
                    }

                    // Season -> Episode Drilldown
                    if isShowOrSeason && !children.isEmpty {
                        let seasonsOnly = children.allSatisfy { $0.type.caseInsensitiveCompare("season") == .orderedSame }
                        let isDrilledIntoSeasonFromShow = item.type.caseInsensitiveCompare("show") == .orderedSame && !seasonsOnly
                        HStack(spacing: 10) {
                            if isDrilledIntoSeasonFromShow {
                                Button {
                                    selectedAudioId = nil
                                    selectedSubId = nil
                                    initializedTargetKey = ""
                                    automaticSubtitleTarget = nil
                                    model.loadPlexChildren(ratingKey: item.ratingKey)
                                } label: {
                                    DialbirdPill(
                                        title: "\(model.loc("common_back")) · \(model.loc("plex_seasons_heading"))",
                                        icon: "chevron.left"
                                    )
                                }
                                .buttonStyle(.dialbirdPillFocus)
                            }
                            let derivedSeasonTitle = isDrilledIntoSeasonFromShow
                                ? children.first(where: { !$0.parentTitle.isEmpty })?.parentTitle
                                : nil
                            Text(derivedSeasonTitle ?? model.loc(seasonsOnly ? "plex_seasons_heading" : "plex_episodes_heading"))
                                .font(DialbirdTheme.font(15, weight: .bold))
                        }
                        ForEach(Array(children.enumerated()), id: \.offset) { idx, child in
                            HStack(spacing: 8) {
                                Button {
                                    if child.type.caseInsensitiveCompare("season") == .orderedSame {
                                        selectedAudioId = nil
                                        selectedSubId = nil
                                        initializedTargetKey = ""
                                        automaticSubtitleTarget = nil
                                        model.loadPlexChildren(ratingKey: child.ratingKey)
                                    } else {
                                        let nextEp = (idx + 1 < children.count) ? children[idx + 1] : nil
                                        let matchesSelectedTarget = (child.ratingKey == playableTarget?.ratingKey)
                                        let epAudioId: Int64? = matchesSelectedTarget ? selectedAudioId : nil
                                        let epSubId: Int64? = matchesSelectedTarget ? selectedSubId : nil
                                        model.dismissPlexDetail()
                                        model.openPlexPlayback(
                                            item: matchesSelectedTarget ? (playableTarget ?? child) : child,
                                            nextEpisode: nextEp,
                                            episodeQueue: children,
                                            startOver: false,
                                            modeOverride: selectedMode,
                                            selectedAudioStreamId: epAudioId,
                                            selectedSubtitleStreamId: epSubId,
                                            automaticSubtitles: matchesSelectedTarget && automaticSubtitleTarget == child.ratingKey
                                        )
                                    }
                                } label: {
                                    let isEp = child.type.caseInsensitiveCompare("episode") == .orderedSame
                                    let hideEpSpoiler = st.hideUnstartedEpisodeSpoilers && isEp && !child.isWatched && child.viewOffsetMs <= 0
                                    HStack(spacing: 10) {
                                        if isEp {
                                            let epPath = hideEpSpoiler ? "" : (!child.thumb.isEmpty ? child.thumb : child.art)
                                            let epUrl = (!epPath.isEmpty && !plex.activeBaseUrl.isEmpty)
                                                ? PlexClient.Companion.shared.buildImageUrl(baseUrl: plex.activeBaseUrl, thumbOrArtPath: epPath, token: "", maxWidth: 320, maxHeight: 180)
                                                : ""
                                            ZStack(alignment: .bottom) {
                                                RoundedRectangle(cornerRadius: 6).fill(theme.pillIdle)
                                                if !epUrl.isEmpty {
                                                    DialbirdAsyncImage(urlString: epUrl, contentMode: .fill, maxPixelSize: 640) {
                                                        Image(systemName: "film").foregroundStyle(theme.textSubtle)
                                                    }
                                                } else {
                                                    Image(systemName: "film").foregroundStyle(theme.textSubtle)
                                                }
                                                if !child.isWatched && child.durationMs > 0 && child.viewOffsetMs > 0 {
                                                    ProgressView(value: min(1.0, Double(child.viewOffsetMs) / Double(child.durationMs)))
                                                        .tint(theme.accent)
                                                }
                                            }
                                            .frame(width: 88, height: 50)
                                            .clipShape(RoundedRectangle(cornerRadius: 6))
                                        }
                                        VStack(alignment: .leading, spacing: 2) {
                                            let prefix: String = {
                                                if isEp, let epNum = child.index?.intValue {
                                                    return "\(epNum). "
                                                }
                                                return ""
                                            }()
                                            Text("\(prefix)\(child.title)")
                                                .lineLimit(1)
                                            if hideEpSpoiler {
                                                Text(model.loc("vod_episode_spoiler_hidden"))
                                                    .font(.caption)
                                                    .foregroundStyle(.secondary)
                                                    .lineLimit(1)
                                            } else if isEp && !child.summary.isEmpty {
                                                Text(child.summary)
                                                    .font(.caption)
                                                    .foregroundStyle(.secondary)
                                                    .lineLimit(2)
                                            }
                                        }
                                        Spacer()
                                        if child.type.caseInsensitiveCompare("season") == .orderedSame && child.unwatchedCount > 0 {
                                            Text(model.loc("plex_unwatched_count", Int64(child.unwatchedCount)))
                                                .font(.caption)
                                                .foregroundStyle(theme.accentText)
                                        } else if child.isWatched {
                                            Image(systemName: "checkmark.circle.fill")
                                                .foregroundStyle(theme.accent)
                                        }
                                        if child.durationMs >= 60_000 {
                                            Text("\(child.durationMs / 60_000)m")
                                                .font(.caption)
                                                .foregroundStyle(.secondary)
                                        }
                                        Image(systemName: child.type.caseInsensitiveCompare("season") == .orderedSame ? "chevron.right" : "play.circle")
                                    }
                                    .padding(.vertical, 6)
                                }
                                .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                                if child.type.caseInsensitiveCompare("episode") == .orderedSame,
                                   !st.isMutationRestricted,
                                   (child.primaryMedia?.parts.count ?? 1) <= 1,
                                   OfflineDownloadPolicy.shared.allowsEnqueue(
                                       categoryName: child.librarySectionTitle,
                                       contentRating: child.contentRating,
                                       state: st
                                   ) {
                                    downloadControl(applyingChosenVersion(child) ?? child, mode: .original, state: st) {
                                        Image(systemName: "arrow.down.circle")
                                            .accessibilityLabel(model.loc("plex_download_original"))
                                    }
                                }
                            }
                        }
                    }
                }
                .padding(20)
            }
            .navigationTitle(item.title)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.loc("common_close")) { model.dismissPlexDetail() }
                }
            }
            .onAppear {
                selectedMode = plex.preferredPlaybackMode
                syncStreamSelection(target: playableTarget)
            }
            .onChange(of: item.ratingKey) { _, _ in
                selectedAudioId = nil
                selectedSubId = nil
                initializedTargetKey = ""
                automaticSubtitleTarget = nil
            }
            .onChange(of: streamSelectionKey(playableTarget)) { _, _ in
                syncStreamSelection(target: playableTarget)
            }
            .alert(
                {
                    let pending = confirmMarkWatched
                    let pendingIsContainer = pending.map {
                        $0.item.type.caseInsensitiveCompare("show") == .orderedSame
                            || $0.item.type.caseInsensitiveCompare("season") == .orderedSame
                    } ?? isShowOrSeason
                    if pendingIsContainer {
                        return model.loc((pending?.watched ?? true) ? "vod_mark_all_watched_title" : "vod_mark_all_unwatched_title")
                    }
                    return model.loc((pending?.watched ?? true) ? "vod_mark_watched" : "vod_mark_unwatched")
                }(),
                isPresented: Binding(
                    get: { confirmMarkWatched != nil },
                    set: { if !$0 { confirmMarkWatched = nil } }
                )
            ) {
                Button(model.loc("common_cancel"), role: .cancel) { confirmMarkWatched = nil }
                if let pending = confirmMarkWatched {
                    Button(model.loc(pending.watched ? "vod_mark_watched" : "vod_mark_unwatched")) {
                        confirmMarkWatched = nil
                        markWatchedBusy = true
                        Task {
                            let ok = (try? await model.store.setPlexItemWatched(item: pending.item, watched: pending.watched))?.boolValue == true
                            markWatchedBusy = false
                            if !ok {
                                model.store.showToast(msg: model.loc("vod_mark_watched_failed"), action: nil)
                            }
                        }
                    }
                }
            } message: {
                if let pending = confirmMarkWatched {
                    let pendingIsContainer = pending.item.type.caseInsensitiveCompare("show") == .orderedSame
                        || pending.item.type.caseInsensitiveCompare("season") == .orderedSame
                    let ruleWarn = pending.watched && existingRule?.enabled == true && existingRule?.autoDeleteWatchedAndSynced == true
                    if pendingIsContainer {
                        Text(
                            ruleWarn
                                ? "\(model.loc("vod_mark_all_confirm_body", pending.item.title))\n\n\(model.loc("vod_mark_watched_smart_rule_warning"))"
                                : model.loc("vod_mark_all_confirm_body", pending.item.title)
                        )
                    } else {
                        Text(model.loc("vod_mark_watched_smart_rule_warning"))
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func versionPicker(_ target: PlexMediaItem) -> some View {
        let options = PlexBadgeHelper.versionOptions(for: target) { model.loc("plex_version_number", Int64($0)) }
        if !options.isEmpty {
            let currentPartId = target.primaryMedia?.startPart?.id
            VStack(alignment: .leading, spacing: 6) {
                Text(model.loc("plex_versions_title"))
                    .font(DialbirdTheme.font(13, weight: .semibold))
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 6) {
                        ForEach(options) { option in
                            Button {
                                if model.selectPlexVersion(item: target, partId: option.id) {
                                    chosenVersions[target.ratingKey] = option.id
                                } else {
                                    model.store.showToast(msg: model.loc("parental_access_required"), action: nil)
                                }
                            } label: {
                                DialbirdPill(title: option.label, isSelected: currentPartId == option.id)
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func downloadControl<Label: View>(
        _ target: PlexMediaItem,
        mode: PlexDownloadMode,
        state st: MainUiState,
        @ViewBuilder label: () -> Label
    ) -> some View {
        let row = OfflineDownloadPresentation.plexRow(
            in: st.vodDownloads,
            profileId: st.activeProfile.id,
            serverMachineId: st.plex.serverMachineId,
            plexUserUuid: st.plex.activeHomeUserUuid,
            ratingKey: target.ratingKey,
            downloadMode: mode.name,
            downloadId: OfflineDownloadPresentation.plexVersionDownloadId(
                for: target,
                mode: mode,
                profileId: st.activeProfile.id,
                serverMachineId: st.plex.serverMachineId,
                plexUserUuid: st.plex.activeHomeUserUuid
            )
        )
        if let row {
            HStack(spacing: 6) {
                label()
                Text(OfflineDownloadPresentation.statusKey(row.status).map { model.loc($0) } ?? row.status)
                    .font(DialbirdTheme.font(11, weight: .bold))
                    .foregroundStyle(theme.accentText)
                if OfflineDownloadPresentation.canRetry(row.status) {
                    Button(model.loc("common_retry")) { model.resumeVodDownload(downloadId: row.downloadId) }
                        .buttonStyle(.bordered)
                }
            }
        } else {
            // Planning is keyed by title, so a second request for any quality would cancel the first.
            let key = target.ratingKey
            Button {
                planningDownloadKeys.insert(key)
                model.enqueuePlexDownload(item: target, mode: mode) {
                    planningDownloadKeys.remove(key)
                }
            } label: {
                label()
            }
            .buttonStyle(.bordered)
            .disabled(planningDownloadKeys.contains(key))
        }
    }

    private func streamSelectionKey(_ target: PlexMediaItem?) -> String {
        guard let target else { return "" }
        let ids = (target.primaryPart?.streams ?? []).map { String($0.id) }.joined(separator: ",")
        // Track ids belong to one file, so another version starts from its own default tracks.
        let partId = target.primaryPart.map { String($0.id) } ?? ""
        return target.ratingKey + ":" + partId + ":" + ids
    }

    private func syncStreamSelection(target: PlexMediaItem?) {
        let key = streamSelectionKey(target)
        guard let target, key != initializedTargetKey else { return }
        initializedTargetKey = key
        automaticSubtitleTarget = nil
        let streams = target.primaryPart?.streams ?? []
        let audio = streams.filter { $0.isAudio }
        let subs = streams.filter { $0.isSubtitle }
        selectedAudioId = audio.first(where: { $0.selected })?.id ?? audio.first?.id
        selectedSubId = subs.first(where: { $0.selected })?.id
    }
}
