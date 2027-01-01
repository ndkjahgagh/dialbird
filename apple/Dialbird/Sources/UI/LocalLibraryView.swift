import SwiftUI
import DialbirdCore
#if !os(tvOS)
import UniformTypeIdentifiers
#endif

/// Read-only, 100% signed-out Local Media Library view (G01).
/// - On iOS/iPadOS: opens single files or folder roots via system `.fileImporter`, manages security-scoped
///   grants, live scan progress, skipped entries, reconnect/forget (never deleting disk files), and edition playback.
/// - On tvOS: gracefully informs the user that system folder pickers are unavailable on Apple TV without dead buttons.
struct LocalLibraryView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dialbirdTheme) private var theme

    #if !os(tvOS)
    private enum ImporterMode: Equatable {
        case openFile
        case addFolder
        case reconnectRoot(String)

        var allowedTypes: [UTType] {
            switch self {
            case .openFile: return [.movie, .audiovisualContent]
            case .addFolder, .reconnectRoot: return [.folder]
            }
        }
    }

    @State private var importerMode: ImporterMode?
    #endif
    @State private var pendingForgetRoot: LocalMediaRootEntity?

    var body: some View {
        let local = model.localMediaSlice
        let st = model.currentState
        let restricted = model.shellSlice.isMutationRestricted

        ScrollView {
            LazyVStack(alignment: .leading, spacing: 18) {
                headerRow(local: local, restricted: restricted)

                #if os(tvOS)
                tvOsNoticeCard
                #endif

                if let activeScan = local.activeScan, activeScan.isRunning {
                    activeScanCard(activeScan)
                }

                if let status = local.statusMessage, !status.isEmpty {
                    bannerCard(text: status, isError: false)
                }

                if let err = model.localMediaOperationError ?? local.errorMessage, !err.isEmpty {
                    bannerCard(text: err, isError: true)
                }

                if let scanWithSkipped = (local.activeScan?.skippedCount ?? 0) > 0
                    ? local.activeScan
                    : ((local.lastCompletedScan?.skippedCount ?? 0) > 0 ? local.lastCompletedScan : nil) {
                    skippedEntriesCard(scanWithSkipped)
                }

                if !local.roots.isEmpty {
                    rootsSection(local.roots, restricted: restricted)
                }

                editionsSection(local.editions, state: st)
            }
            .padding(20)
        }
        #if !os(tvOS)
        .fileImporter(
            isPresented: Binding(
                get: { importerMode != nil },
                set: { if !$0 { importerMode = nil } }
            ),
            allowedContentTypes: importerMode?.allowedTypes ?? [.folder],
            allowsMultipleSelection: false
        ) { result in
            let currentMode = importerMode
            importerMode = nil
            guard case .success(let urls) = result, let pickedUrl = urls.first, let currentMode else { return }
            Task {
                switch currentMode {
                case .openFile:
                    _ = await model.openLocalMediaSingleFile(url: pickedUrl)
                case .addFolder:
                    _ = await model.addLocalMediaRoot(url: pickedUrl)
                case .reconnectRoot(let rootId):
                    _ = await model.reconnectLocalMediaRoot(rootId: rootId, url: pickedUrl)
                }
            }
        }
        #endif
        .alert(
            model.loc("local_media_forget_confirm_title"),
            isPresented: Binding(
                get: { pendingForgetRoot != nil },
                set: { if !$0 { pendingForgetRoot = nil } }
            ),
            presenting: pendingForgetRoot
        ) { root in
            Button(model.loc("local_media_forget_btn"), role: .destructive) {
                pendingForgetRoot = nil
                Task { await model.forgetLocalMediaRoot(rootId: root.rootId, clearProgress: false) }
            }
            Button(model.loc("common_cancel"), role: .cancel) {
                pendingForgetRoot = nil
            }
        } message: { root in
            Text(model.loc("local_media_forget_confirm_body", root.displayName))
        }
    }

    @ViewBuilder
    private func headerRow(local: AppleLocalMediaSlice, restricted: Bool) -> some View {
        ViewThatFits(in: .horizontal) {
            HStack(alignment: .center, spacing: 12) {
                headerTitleBlock
                Spacer()
                headerActions(local: local, restricted: restricted)
            }
            VStack(alignment: .leading, spacing: 10) {
                headerTitleBlock
                headerActions(local: local, restricted: restricted)
            }
        }
    }

    private var headerTitleBlock: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(model.loc("nav_local_library"))
                .font(DialbirdTheme.font(26, weight: .bold))
                .foregroundStyle(theme.textPrimary)
            Text(model.loc("local_media_subtitle"))
                .font(DialbirdTheme.font(13))
                .foregroundStyle(theme.textMuted)
        }
    }

    @ViewBuilder
    private func headerActions(local: AppleLocalMediaSlice, restricted: Bool) -> some View {
        #if !os(tvOS)
        HStack(spacing: 10) {
            if local.supportsSingleFilePicker {
                Button {
                    importerMode = .openFile
                } label: {
                    DialbirdPill(title: model.loc("local_media_open_file_btn"), icon: "doc.badge.plus")
                }
                .buttonStyle(.dialbirdPillFocus)
                .disabled(restricted)
            }
            if local.supportsFolderPicker {
                Button {
                    importerMode = .addFolder
                } label: {
                    DialbirdPill(title: model.loc("local_media_add_folder_btn"), isSelected: true, icon: "folder.badge.plus")
                }
                .buttonStyle(.dialbirdPillFocus)
                .disabled(restricted)
            }
        }
        #else
        EmptyView()
        #endif
    }

    #if os(tvOS)
    private var tvOsNoticeCard: some View {
        DialbirdSurfaceCard {
            HStack(alignment: .top, spacing: 12) {
                Image(systemName: "appletv.fill")
                    .font(.system(size: 20, weight: .semibold))
                    .foregroundStyle(theme.accentText)
                VStack(alignment: .leading, spacing: 4) {
                    Text(model.loc("local_media_tvos_notice_title"))
                        .font(DialbirdTheme.font(15, weight: .semibold))
                        .foregroundStyle(theme.textPrimary)
                    Text(model.loc("local_media_tvos_notice"))
                        .font(DialbirdTheme.font(13))
                        .foregroundStyle(theme.textMuted)
                }
                Spacer(minLength: 0)
            }
        }
    }
    #endif

    private func activeScanCard(_ scan: LocalMediaScanProgress) -> some View {
        DialbirdSurfaceCard {
            HStack(spacing: 12) {
                ProgressView()
                    .tint(theme.accent)
                VStack(alignment: .leading, spacing: 2) {
                    Text(model.loc("local_media_scanning_title"))
                        .font(DialbirdTheme.font(14, weight: .semibold))
                        .foregroundStyle(theme.textPrimary)
                    Text(model.loc(
                        "local_media_scan_progress",
                        Int64(scan.scannedCount),
                        Int64(scan.videoCount),
                        Int64(scan.subtitleCount),
                        Int64(scan.skippedCount)
                    ))
                    .font(DialbirdTheme.font(12))
                    .foregroundStyle(theme.textMuted)
                }
                Spacer()
                Button(model.loc("common_cancel")) {
                    model.cancelLocalMediaScan()
                }
                .buttonStyle(.bordered)
            }
        }
    }

    private func skippedEntriesCard(_ scan: LocalMediaScanProgress) -> some View {
        DialbirdSurfaceCard(padding: 12) {
            VStack(alignment: .leading, spacing: 6) {
                Text(model.loc("local_media_skipped_header", Int64(scan.skippedCount)))
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.warning)
                ForEach(Array(scan.skippedEntries.prefix(5).enumerated()), id: \.offset) { _, entry in
                    Text("• \(entry.relativePath) — \(entry.reason)")
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.textMuted)
                        .lineLimit(2)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func bannerCard(text: String, isError: Bool) -> some View {
        DialbirdSurfaceCard(padding: 12) {
            HStack(spacing: 10) {
                Image(systemName: isError ? "exclamationmark.triangle.fill" : "info.circle.fill")
                    .foregroundStyle(isError ? theme.error : theme.accentText)
                Text(text)
                    .font(DialbirdTheme.font(13))
                    .foregroundStyle(theme.textPrimary)
                Spacer(minLength: 0)
            }
        }
    }

    @ViewBuilder
    private func rootsSection(_ roots: [LocalMediaRootEntity], restricted: Bool) -> some View {
        Text(model.loc("local_media_roots_section"))
            .font(DialbirdTheme.font(17, weight: .bold))
            .foregroundStyle(theme.textPrimary)
        ForEach(roots, id: \.rootId) { root in
            rootCard(root, restricted: restricted)
        }
    }

    private func rootCard(_ root: LocalMediaRootEntity, restricted: Bool) -> some View {
        let isGranted = root.permissionStatus == LocalMediaRootEntity.companion.STATUS_GRANTED
        let isDirectory = root.scope == LocalMediaRootEntity.companion.SCOPE_DIRECTORY
        return DialbirdSurfaceCard(padding: 14) {
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 10) {
                    Image(systemName: isDirectory ? "folder.fill" : "film.fill")
                        .foregroundStyle(isGranted ? theme.accentText : theme.warning)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(root.displayName)
                            .font(DialbirdTheme.font(15, weight: .semibold))
                            .foregroundStyle(theme.textPrimary)
                            .lineLimit(1)
                        Text(model.loc(
                            "local_media_root_stats",
                            Int64(root.lastScanCount),
                            Int64(root.lastSkippedCount)
                        ))
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.textMuted)
                    }
                    Spacer()
                    if !isGranted {
                        Text(root.permissionStatus)
                            .font(DialbirdTheme.font(10, weight: .bold))
                            .padding(.horizontal, 8)
                            .padding(.vertical, 3)
                            .background(Capsule().fill(theme.warning.opacity(0.2)))
                            .foregroundStyle(theme.warning)
                    }
                }
                if !isGranted {
                    Text(model.loc("local_media_root_disconnected_msg"))
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(theme.warning)
                }
                HStack(spacing: 8) {
                    #if !os(tvOS)
                    if !isGranted && isDirectory {
                        Button(model.loc("local_media_reconnect_btn")) {
                            importerMode = .reconnectRoot(root.rootId)
                        }
                        .buttonStyle(.dialbirdPrimary)
                        .tint(theme.accent)
                        .disabled(restricted)
                    }
                    #endif
                    if isGranted && isDirectory {
                        Button(model.loc("local_media_rescan_btn")) {
                            model.scanLocalMediaRoot(rootId: root.rootId)
                        }
                        .buttonStyle(.bordered)
                        .disabled(restricted)
                    }
                    Button(model.loc("local_media_forget_btn"), role: .destructive) {
                        pendingForgetRoot = root
                    }
                    .buttonStyle(.bordered)
                    .disabled(restricted)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    @ViewBuilder
    private func editionsSection(_ editions: [LocalMediaEditionWithDetails], state st: MainUiState) -> some View {
        Text(model.loc("local_media_editions_section"))
            .font(DialbirdTheme.font(17, weight: .bold))
            .foregroundStyle(theme.textPrimary)
        if editions.isEmpty {
            DialbirdSurfaceCard {
                Text(model.loc("local_media_empty_body"))
                    .font(DialbirdTheme.font(13))
                    .foregroundStyle(theme.textMuted)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
        } else {
            LazyVGrid(columns: [GridItem(.adaptive(minimum: st.isTvDevice ? 300 : 250), spacing: 12)], spacing: 12) {
                ForEach(editions, id: \.edition.editionId) { detail in
                    editionCard(detail)
                }
            }
        }
    }

    private func editionCard(_ detail: LocalMediaEditionWithDetails) -> some View {
        let edition = detail.edition
        let subtitleCount = detail.tracks.filter {
            $0.kind == LocalMediaTrackEntity.companion.KIND_SUBTITLE
        }.count
        let progressMs = detail.progress?.confirmedPartPositionMs ?? 0
        let durationMs = max(edition.durationMs, detail.progress?.durationMs ?? 0)
        let hasResume = progressMs > 10_000 && detail.progress?.completed != true
        let isAvailable = edition.availabilityStatus == LocalMediaAssetEntity.companion.AVAILABILITY_AVAILABLE
            && detail.root.permissionStatus == LocalMediaRootEntity.companion.STATUS_GRANTED
        let pct = durationMs > 0 ? min(1.0, max(0.0, Double(progressMs) / Double(durationMs))) : 0.0

        return DialbirdSurfaceCard(padding: 14) {
            VStack(alignment: .leading, spacing: 8) {
                HStack(alignment: .top, spacing: 8) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(edition.title)
                            .font(DialbirdTheme.font(15, weight: .semibold))
                            .foregroundStyle(theme.textPrimary)
                            .lineLimit(2)
                        if !edition.cutLabel.isEmpty {
                            Text(edition.cutLabel)
                                .font(DialbirdTheme.font(11, weight: .medium))
                                .foregroundStyle(theme.accentText)
                                .lineLimit(1)
                        }
                    }
                    Spacer(minLength: 0)
                    if !isAvailable {
                        Text(edition.availabilityStatus)
                            .font(DialbirdTheme.font(10, weight: .bold))
                            .foregroundStyle(theme.warning)
                    }
                }

                let metaParts: [String] = [
                    durationMs > 0 ? DialbirdTimeFormatter.formatDuration(ms: durationMs) : nil,
                    detail.parts.count > 1 ? model.loc("local_media_parts_count", Int64(detail.parts.count)) : nil,
                    subtitleCount > 0 ? model.loc("local_media_subtitles_count", Int64(subtitleCount)) : nil,
                ].compactMap { $0 }
                if !metaParts.isEmpty {
                    Text(metaParts.joined(separator: " · "))
                        .font(DialbirdTheme.font(11))
                        .foregroundStyle(theme.textMuted)
                }

                if hasResume && pct > 0 {
                    ProgressView(value: pct)
                        .tint(theme.accent)
                }

                HStack(spacing: 8) {
                    Button(hasResume ? model.loc("common_resume") : model.loc("common_play")) {
                        model.playLocalMediaEdition(editionId: edition.editionId, startOver: false)
                    }
                    .buttonStyle(.dialbirdPrimary)
                    .tint(theme.accent)
                    .disabled(!isAvailable)
                    .playbackLaunchFocus()

                    if hasResume {
                        Button(model.loc("player_start_over")) {
                            model.playLocalMediaEdition(editionId: edition.editionId, startOver: true)
                        }
                        .buttonStyle(.bordered)
                        .disabled(!isAvailable)
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }
}
