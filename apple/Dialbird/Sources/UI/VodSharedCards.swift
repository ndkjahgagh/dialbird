import SwiftUI
import DialbirdCore

/// Shared VOD watchlist card reused by `WatchNowHomeView` and `OnDemandView` (`A-MOD-2`).
struct DialbirdWatchlistCard: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    let item: VodWatchlistItem
    let cardWidth: CGFloat
    let cardPadding: CGFloat
    let titleFontSize: CGFloat
    let onOpen: () -> Void

    init(
        item: VodWatchlistItem,
        cardWidth: CGFloat = 200,
        cardPadding: CGFloat = 12,
        titleFontSize: CGFloat = 14,
        onOpen: @escaping () -> Void
    ) {
        self.item = item
        self.cardWidth = cardWidth
        self.cardPadding = cardPadding
        self.titleFontSize = titleFontSize
        self.onOpen = onOpen
    }

    var body: some View {
        DialbirdSurfaceCard(padding: cardPadding) {
            VStack(alignment: .leading, spacing: cardPadding >= 12 ? 8 : 6) {
                HStack(spacing: 6) {
                    Text((item.sourceId == "jellyfin" ? "jellyfin" : item.itemKind).uppercased())
                        .font(DialbirdTheme.font(10, weight: .bold))
                        .foregroundStyle(theme.accentText)
                    Spacer()
                    Button {
                        guard !model.currentState.isMutationRestricted else { return }
                        _ = model.store.toggleVodWatchlist(item: item)
                    } label: {
                        Image(systemName: "bookmark.slash")
                            .font(.system(size: 16))
                            .foregroundStyle(theme.textSubtle)
                            .frame(minWidth: 44, minHeight: 44)
                            .contentShape(Rectangle())
                    }
                    .disabled(model.shellSlice.isMutationRestricted)
                    .accessibilityLabel(model.loc("vod_watchlist_remove"))
                    .buttonStyle(.dialbirdFocus(cornerRadius: 8))
                }
                Button(action: onOpen) {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(item.title)
                            .font(DialbirdTheme.font(titleFontSize, weight: .semibold))
                            .foregroundStyle(theme.textPrimary)
                            .lineLimit(2)
                        if !item.year.isEmpty {
                            Text(item.year)
                                .font(DialbirdTheme.font(11))
                                .foregroundStyle(theme.textMuted)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .buttonStyle(.dialbirdFocus(cornerRadius: 10))
                .playbackLaunchFocus()
            }
            .frame(width: cardWidth, alignment: .leading)
        }
    }
}

/// Unified offline download card shared across Home, On Demand, and Plex Downloads (`A-MOD-2`).
struct DialbirdOfflineDownloadCard: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    let download: VodDownloadEntity
    let isMutationRestricted: Bool
    let showPlexModeAndError: Bool
    let fixedWidth: CGFloat?
    @State private var pendingDelete: VodDownloadEntity?

    init(
        download: VodDownloadEntity,
        isMutationRestricted: Bool,
        showPlexModeAndError: Bool = true,
        fixedWidth: CGFloat? = nil
    ) {
        self.download = download
        self.isMutationRestricted = isMutationRestricted
        self.showPlexModeAndError = showPlexModeAndError
        self.fixedWidth = fixedWidth
    }

    var body: some View {
        let isCompleted = download.status == VodDownloadEntity.companion.STATUS_COMPLETED
        let isFailed = download.status == VodDownloadEntity.companion.STATUS_FAILED
        let isActive = download.status == VodDownloadEntity.companion.STATUS_DOWNLOADING
            || download.status == VodDownloadEntity.companion.STATUS_QUEUED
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
                        .foregroundStyle(isFailed ? theme.error : (isCompleted ? theme.liveGreen : theme.accentText))
                }

                if showPlexModeAndError && download.sourceId == "plex" {
                    Text(plexModeLabel)
                        .font(DialbirdTheme.font(10))
                        .foregroundStyle(theme.textMuted)
                }

                if download.totalBytes > 0 && !isCompleted {
                    ProgressView(
                        value: Double(min(download.bytesDownloaded, download.totalBytes)),
                        total: Double(download.totalBytes)
                    )
                    .tint(theme.accent)
                }

                Text(totalStr.isEmpty ? bytesStr : "\(bytesStr) / \(totalStr)")
                    .font(DialbirdTheme.font(11))
                    .foregroundStyle(theme.textMuted)

                if isCompleted,
                   let subtitleWarning = model.store.vodDownloadController.missingMandatorySubtitleWarning(entry: download),
                   !subtitleWarning.isEmpty {
                    Label(subtitleWarning, systemImage: "exclamationmark.triangle.fill")
                        .font(DialbirdTheme.font(11, weight: .semibold))
                        .foregroundStyle(theme.warning)
                        .lineLimit(3)
                }

                if showPlexModeAndError, let errKey = PlexBadgeHelper.downloadErrorKey(for: download) {
                    Text(model.loc(errKey))
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(
                            download.status == VodDownloadEntity.companion.STATUS_PAUSED ? theme.warning : theme.error
                        )
                        .lineLimit(2)
                }

                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 8) {
                        actions(completed: isCompleted, active: isActive, failed: isFailed)
                    }
                    .fixedSize(horizontal: true, vertical: false)
                    VStack(alignment: .leading, spacing: 8) {
                        actions(completed: isCompleted, active: isActive, failed: isFailed)
                    }
                }
            }
            .frame(width: fixedWidth.map { theme.isTv ? $0 * 1.6 : $0 }, alignment: .leading)
            .frame(maxWidth: fixedWidth == nil ? .infinity : nil, alignment: .leading)
        }
        .offlineDownloadDeleteAlert(pending: $pendingDelete)
    }

    @ViewBuilder
    private func actions(completed isCompleted: Bool, active isActive: Bool, failed isFailed: Bool) -> some View {
        if isCompleted {
            Button(model.loc("vod_play_offline_btn")) {
                model.playOfflineDownload(downloadId: download.downloadId)
            }
            .buttonStyle(.dialbirdPrimary)
            .playbackLaunchFocus()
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
            .buttonStyle(.dialbirdPrimary)
            .tint(theme.accent)
        }

        if !isMutationRestricted {
            Button(model.loc("common_delete"), role: .destructive) {
                pendingDelete = download
            }
            .buttonStyle(.bordered)
        }
    }

    private var plexModeLabel: String {
        switch download.downloadMode {
        case "TRANSCODED_1080P_8M": return model.loc("plex_download_qsv_1080p")
        case "TRANSCODED_720P_4M": return model.loc("plex_download_qsv_720p")
        case "TRANSCODED_480P_2M": return model.loc("plex_download_480p")
        default: return model.loc("plex_download_original")
        }
    }
}

/// Shared Jellyfin streaming bitrate cap presets (`A-PARITY-2`), matching Android/Desktop presets.
enum JellyfinBitratePresets {
    static let optionsBps: [Int32] = [0, 20_000_000, 12_000_000, 8_000_000, 4_000_000, 2_000_000]

    @MainActor
    static func label(for bps: Int32, model: AppModel) -> String {
        if bps <= 0 {
            return model.loc("settings_plex_bitrate_original")
        }
        return model.loc("settings_plex_bitrate_mbps", Int64(max(1, bps / 1_000_000)))
    }

    static func nextBps(after current: Int32) -> Int32 {
        if let idx = optionsBps.firstIndex(of: current) {
            return optionsBps[(idx + 1) % optionsBps.count]
        }
        return optionsBps.first ?? 0
    }
}
