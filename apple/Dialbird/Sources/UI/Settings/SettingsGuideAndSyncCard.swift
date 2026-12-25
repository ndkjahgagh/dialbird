import SwiftUI
import DialbirdCore

/// Guide/Timezone, Background Sync Schedule, and Storage Maintenance cards split from `SettingsView` (`A-MOD-1`, `A-PARITY-2`).
extension SettingsView {
    @ViewBuilder
    func guideAndTimezoneCard(_ st: MainUiState) -> some View {
        settingsCard(model.loc("settings_guide_tz_mv_title")) {
            Text(model.loc("settings_guide_tz_mv_subtitle"))
                .font(DialbirdTheme.font(12))
                .foregroundStyle(theme.textMuted)

            Toggle(model.loc("settings_preview_in_guide_title"), isOn: Binding(
                get: { st.previewInGuide },
                set: { model.store.setPreviewInGuide(enabled: $0) }
            ))
            .foregroundStyle(theme.textPrimary)
            Text(model.loc("settings_preview_in_guide_subtitle"))
                .font(DialbirdTheme.font(11))
                .foregroundStyle(theme.textMuted)

            Toggle(model.loc("settings_auto_preview_guide_title"), isOn: Binding(
                get: { st.autoPreviewInGuide },
                set: { model.store.setAutoPreviewInGuide(enabled: $0) }
            ))
            .foregroundStyle(theme.textPrimary)
            .disabled(!st.previewInGuide)
            Text(model.loc("settings_auto_preview_guide_subtitle"))
                .font(DialbirdTheme.font(11))
                .foregroundStyle(theme.textMuted)

            Toggle(model.loc("settings_corner_clock_title"), isOn: Binding(
                get: { st.showCornerClock },
                set: { model.store.setShowCornerClock(enabled: $0) }
            ))
            .foregroundStyle(theme.textPrimary)
            Text(model.loc("settings_corner_clock_subtitle"))
                .font(DialbirdTheme.font(11))
                .foregroundStyle(theme.textMuted)

            Toggle(model.loc("settings_invert_zap_title"), isOn: Binding(
                get: { st.invertChannelUpDown },
                set: { model.store.setInvertChannelUpDown(enabled: $0) }
            ))
            .foregroundStyle(theme.textPrimary)
            Text(model.loc("settings_invert_zap_subtitle"))
                .font(DialbirdTheme.font(11))
                .foregroundStyle(theme.textMuted)

            Toggle(model.loc("settings_use_24h_title"), isOn: Binding(
                get: { st.use24HourTime },
                set: { model.setUse24HourTime($0) }
            ))
            .foregroundStyle(theme.textPrimary)

            let activeTz = DialbirdTimeFormatter.resolvedTimeZone(
                useDeviceLocal: st.useDeviceLocalTimezone,
                manualId: st.manualTimezoneId
            )
            Toggle(model.loc("settings_use_device_tz_title"), isOn: Binding(
                get: { st.useDeviceLocalTimezone },
                set: { model.setUseDeviceLocalTimezone($0) }
            ))
            .foregroundStyle(theme.textPrimary)
            Text(
                st.useDeviceLocalTimezone
                    ? model.loc("settings_using_device_tz", activeTz.identifier)
                    : model.loc("settings_using_manual_tz", st.manualTimezoneId.isEmpty ? activeTz.identifier : st.manualTimezoneId)
            )
            .font(DialbirdTheme.font(11))
            .foregroundStyle(theme.textMuted)

            if !st.useDeviceLocalTimezone {
                VStack(alignment: .leading, spacing: 6) {
                    Text(model.loc("settings_manual_tz_override"))
                        .font(DialbirdTheme.font(13, weight: .semibold))
                        .foregroundStyle(theme.textPrimary)
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(Self.manualTimezones, id: \.id) { tz in
                                Button {
                                    model.setManualTimezoneId(tz.id)
                                } label: {
                                    DialbirdPill(title: model.loc(tz.key), isSelected: st.manualTimezoneId == tz.id)
                                }
                                .buttonStyle(.dialbirdPillFocus)
                            }
                        }
                    }
                }
            }

            Toggle(model.loc("settings_auto_resume_title"), isOn: Binding(
                get: { st.autoResumeLastChannel },
                set: { model.store.setAutoResumeLastChannel(enabled: $0) }
            ))
            .foregroundStyle(theme.textPrimary)
            Text(model.loc("settings_auto_resume_subtitle"))
                .font(DialbirdTheme.font(11))
                .foregroundStyle(theme.textMuted)

            Toggle(model.loc("settings_show_offline_title"), isOn: Binding(
                get: { st.showUnhealthyFeeds },
                set: { model.store.setShowUnhealthyFeeds(show: $0) }
            ))
            .foregroundStyle(theme.textPrimary)
            Text(model.loc("settings_show_offline_subtitle"))
                .font(DialbirdTheme.font(11))
                .foregroundStyle(theme.textMuted)

            // A-PARITY-2: Dummy EPG fallback toggle for unmapped channels.
            Toggle(model.loc("settings_dummy_epg_title"), isOn: Binding(
                get: { dummyEpgFallbackEnabled },
                set: { nextVal in
                    dummyEpgFallbackEnabled = nextVal
                    model.store.setDummyEpgFallbackEnabled(enabled: nextVal)
                }
            ))
            .foregroundStyle(theme.textPrimary)
        }
        .disabled(st.isMutationRestricted)
    }

    /// A-PARITY-2: Background Sync Schedule & Storage Maintenance (Quick-Clean + Safe DB VACUUM).
    @ViewBuilder
    func syncAndStorageMaintenanceCard(_ st: MainUiState) -> some View {
        settingsCard(model.loc("settings_bg_sync_card_title")) {
            Toggle(model.loc("settings_bg_sync_enable_title"), isOn: Binding(
                get: { st.bgSyncEnabled },
                set: { model.store.setBgSyncEnabled(enabled: $0) }
            ))
            .foregroundStyle(theme.textPrimary)

            Toggle(model.loc("settings_sync_on_launch_title"), isOn: Binding(
                get: { st.syncOnLaunch },
                set: { model.store.setSyncOnLaunch(enabled: $0) }
            ))
            .foregroundStyle(theme.textPrimary)

            VStack(alignment: .leading, spacing: 6) {
                Text(model.loc("settings_epg_refresh_interval_title"))
                    .font(DialbirdTheme.font(13, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach([6, 12, 24], id: \.self) { hrs in
                            Button {
                                model.store.setEpgRefreshIntervalHours(hours: Int32(hrs))
                            } label: {
                                DialbirdPill(title: "\(hrs)h", isSelected: Int(st.epgRefreshIntervalHours) == hrs)
                            }
                            .buttonStyle(.dialbirdPillFocus)
                        }
                    }
                }
            }

            Divider().overlay(theme.cardDivider)

            VStack(alignment: .leading, spacing: 8) {
                Text(model.loc("settings_storage_maint_title"))
                    .font(DialbirdTheme.font(14, weight: .semibold))
                    .foregroundStyle(theme.textPrimary)

                if let summary = storageSummary {
                    let dbStr = ByteCountFormatter.string(fromByteCount: summary.databaseBytes, countStyle: .file)
                    let cacheStr = ByteCountFormatter.string(fromByteCount: summary.cacheBytes, countStyle: .file)
                    let freeStr = ByteCountFormatter.string(fromByteCount: summary.freelistBytes, countStyle: .file)
                    Text("DB: \(dbStr) · Cache: \(cacheStr) · Reclaimable: \(freeStr)")
                        .font(DialbirdTheme.font(12))
                        .foregroundStyle(theme.textMuted)
                }

                if !storageActionMessage.isEmpty {
                    Text(storageActionMessage)
                        .font(DialbirdTheme.font(12, weight: .medium))
                        .foregroundStyle(theme.accentText)
                }

                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 10) {
                        Button(model.loc("settings_quick_clean_action")) {
                            guard !storageMaintenanceBusy else { return }
                            storageMaintenanceBusy = true
                            storageActionMessage = ""
                            Task { @MainActor in
                                defer { storageMaintenanceBusy = false }
                                ApplePlexArtworkAuthStore.shared.clearAndPurgeCache()
                                let res = try? await model.store.quickCleanCaches()
                                if let b = try? await model.store.measureStorageBreakdown() {
                                    storageSummary = AppleStorageSummary(
                                        databaseBytes: b.databaseBytes,
                                        cacheBytes: b.artworkCacheBytes + b.playbackCacheBytes,
                                        freelistBytes: b.freelistBytes
                                    )
                                }
                                if res != nil {
                                    storageActionMessage = model.loc("settings_quick_clean_done")
                                }
                            }
                        }
                        .buttonStyle(.bordered)
                        .disabled(storageMaintenanceBusy)

                        Button(model.loc("settings_vacuum_action")) {
                            guard !storageMaintenanceBusy else { return }
                            storageMaintenanceBusy = true
                            storageActionMessage = ""
                            Task { @MainActor in
                                defer { storageMaintenanceBusy = false }
                                let res = try? await model.store.runSafeVacuum(force: false)
                                if let b = try? await model.store.measureStorageBreakdown() {
                                    storageSummary = AppleStorageSummary(
                                        databaseBytes: b.databaseBytes,
                                        cacheBytes: b.artworkCacheBytes + b.playbackCacheBytes,
                                        freelistBytes: b.freelistBytes
                                    )
                                }
                                switch res?.name {
                                case "ELIGIBLE":
                                    storageActionMessage = model.loc("settings_vacuum_done")
                                case "BELOW_SUGGESTION_THRESHOLD":
                                    storageActionMessage = model.loc("settings_vacuum_small")
                                case "INSUFFICIENT_FREE_SPACE":
                                    storageActionMessage = model.loc("settings_vacuum_space")
                                case "INSUFFICIENT_MEMORY":
                                    storageActionMessage = model.loc("settings_vacuum_memory")
                                default:
                                    storageActionMessage = model.loc("settings_vacuum_busy")
                                }
                            }
                        }
                        .buttonStyle(.bordered)
                        .disabled(storageMaintenanceBusy)
                    }
                }
            }
        }
        .disabled(st.isMutationRestricted)
    }
}
