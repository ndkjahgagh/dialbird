package com.dialbird.app.ui.settings.cards

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.StorageMaintenancePolicy
import com.dialbird.app.data.db.StorageMaintenancePolicy.QuickCleanResult
import com.dialbird.app.data.db.StorageMaintenancePolicy.StorageBreakdown
import com.dialbird.app.data.db.StorageMaintenancePolicy.VacuumEligibility
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.settings.LocalSettingRequesters
import com.dialbird.app.ui.settings.OptionChipGroup
import com.dialbird.app.ui.settings.SettingTarget
import com.dialbird.app.ui.settings.settingTargetAnchor
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.vod.formatLocalizedDownloadBytes
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

private const val LOW_RAM_CONFIRM_THRESHOLD_BYTES = 128L * 1024L * 1024L

/**
 * Storage use, quick clean and database compaction. Sizes are read only on request because measuring walks every
 * recording and download.
 */
@Composable
internal fun StorageMaintenanceSection(
    allowed: Boolean,
    syncing: Boolean,
    onMeasure: suspend () -> StorageBreakdown?,
    onQuickClean: suspend () -> QuickCleanResult?,
    onCompact: suspend () -> VacuumEligibility?,
    availableRamBytes: () -> Long = DialbirdDatabase::availableRamBytes,
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var confirmingClean by remember { mutableStateOf(false) }
    var confirmingCompact by remember { mutableStateOf(false) }
    val cleanFocus = remember { FocusRequester() }
    val compactFocus = remember { FocusRequester() }
    var breakdown by remember { mutableStateOf<StorageBreakdown?>(null) }
    var status by remember { mutableStateOf<StringResource?>(null) }

    // Buttons ignore presses while busy instead of disabling, so TV focus stays on the pressed button.
    fun launchTask(failure: StringResource, task: suspend () -> StringResource?) {
        if (busy) return
        busy = true
        status = null
        scope.launch {
            try {
                status = task()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                status = failure
            } finally {
                busy = false
            }
        }
    }

    suspend fun refreshShownBreakdown() {
        if (breakdown != null) breakdown = onMeasure()
    }

    fun runCompact() {
        launchTask(Res.string.settings_vacuum_busy) {
            val message = when (onCompact()) {
                VacuumEligibility.ELIGIBLE -> Res.string.settings_vacuum_done
                VacuumEligibility.BELOW_SUGGESTION_THRESHOLD -> Res.string.settings_vacuum_small
                VacuumEligibility.INSUFFICIENT_FREE_SPACE -> Res.string.settings_vacuum_space
                VacuumEligibility.INSUFFICIENT_MEMORY -> Res.string.settings_vacuum_memory
                null -> Res.string.settings_vacuum_busy
            }
            refreshShownBreakdown()
            message
        }
    }

    fun isCompactMemoryTight(): Boolean {
        val measured = breakdown
        val availRam = measured?.availableRamBytes?.takeIf { it >= 0L } ?: availableRamBytes()
        if (availRam < 0L) return false
        if (measured == null) return availRam < LOW_RAM_CONFIRM_THRESHOLD_BYTES
        val required = StorageMaintenancePolicy.requiredVacuumMemoryBytes(measured.databaseBytes, measured.freelistBytes)
        if (availRam < required) return false
        val tightThreshold = maxOf(
            LOW_RAM_CONFIRM_THRESHOLD_BYTES,
            if (required > Long.MAX_VALUE / 2L) Long.MAX_VALUE else required * 2L,
        )
        return availRam < tightThreshold
    }

    LaunchedEffect(allowed) {
        if (!allowed) {
            confirmingClean = false
            confirmingCompact = false
        }
    }

    RestoreFocusOnOverlayDismiss(
        overlayOpen = confirmingClean && allowed,
        restoreTarget = cleanFocus,
        enabled = LocalIsTvDevice.current,
    )
    RestoreFocusOnOverlayDismiss(
        overlayOpen = confirmingCompact && allowed,
        restoreTarget = compactFocus,
        enabled = LocalIsTvDevice.current,
    )

    OptionChipGroup(
        title = stringResource(Res.string.settings_storage_title),
        subtitle = stringResource(Res.string.settings_storage_subtitle),
        isRadioGroup = false,
        focusRequester = LocalSettingRequesters.current[SettingTarget.Storage],
        modifier = Modifier.settingTargetAnchor(SettingTarget.Storage),
    ) {
        DialbirdActionPill(
            label = stringResource(Res.string.settings_storage_measure),
            enabled = allowed,
            onClick = {
                launchTask(Res.string.settings_storage_unavailable) {
                    val measured = onMeasure()
                    breakdown = measured
                    if (measured == null) Res.string.settings_storage_unavailable else null
                }
            },
        )
        DialbirdActionPill(
            label = stringResource(Res.string.settings_storage_clean),
            enabled = allowed,
            focusRequester = cleanFocus,
            onClick = { if (!busy) confirmingClean = true },
        )
        DialbirdActionPill(
            label = stringResource(Res.string.settings_vacuum_action),
            enabled = allowed && !syncing,
            focusRequester = compactFocus,
            onClick = {
                if (busy) return@DialbirdActionPill
                if (isCompactMemoryTight()) {
                    confirmingCompact = true
                } else {
                    runCompact()
                }
            },
        )
    }
    // P14-05: Show a loading message while Measure, Clean, or Compact is running.
    (status ?: Res.string.common_loading.takeIf { busy })?.let {
        Text(
            text = stringResource(it),
            color = DialbirdTextMuted,
            fontSize = 13.sp,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    if (allowed) breakdown?.let { StorageBreakdownRows(it) }

    if (confirmingClean && allowed) {
        DialbirdConfirmDialog(
            title = stringResource(Res.string.settings_storage_clean),
            body = stringResource(Res.string.settings_storage_clean_body),
            confirmLabel = stringResource(Res.string.common_clear),
            destructive = true,
            onConfirm = {
                confirmingClean = false
                launchTask(Res.string.settings_storage_unavailable) {
                    val message = when (onQuickClean()) {
                        QuickCleanResult.CLEARED -> Res.string.settings_storage_clean_done
                        QuickCleanResult.PLAYBACK_FILES_KEPT -> Res.string.settings_storage_clean_kept
                        null -> Res.string.settings_storage_unavailable
                    }
                    refreshShownBreakdown()
                    message
                }
            },
            onDismiss = { confirmingClean = false },
        )
    }

    if (confirmingCompact && allowed) {
        DialbirdConfirmDialog(
            title = stringResource(Res.string.settings_vacuum_action),
            body = stringResource(Res.string.settings_vacuum_memory_caution),
            confirmLabel = stringResource(Res.string.settings_vacuum_action),
            destructive = false,
            onConfirm = {
                confirmingCompact = false
                runCompact()
            },
            onDismiss = { confirmingCompact = false },
        )
    }
}

@Composable
private fun formatStorageBreakdownSize(
    bytes: Long,
    activeLocale: java.util.Locale,
    isRtl: Boolean,
): String = LocaleFormatters.bidiWrap(formatLocalizedDownloadBytes(bytes, activeLocale), isRtl)

@Composable
private fun StorageBreakdownRows(breakdown: StorageBreakdown) {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val activeLocale = rememberActiveDialbirdLocale()
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        StorageRow(Res.string.settings_storage_database, formatStorageBreakdownSize(breakdown.databaseBytes + breakdown.walBytes, activeLocale, isRtl))
        StorageRow(Res.string.settings_storage_artwork, formatStorageBreakdownSize(breakdown.artworkCacheBytes, activeLocale, isRtl))
        StorageRow(Res.string.settings_storage_playback, formatStorageBreakdownSize(breakdown.playbackCacheBytes, activeLocale, isRtl))
        StorageRow(Res.string.settings_storage_downloads, formatStorageBreakdownSize(breakdown.offlineDownloadsBytes, activeLocale, isRtl))
        StorageRow(Res.string.settings_storage_recordings, formatStorageBreakdownSize(breakdown.recordingsBytes, activeLocale, isRtl))
        StorageRow(Res.string.settings_storage_total, formatStorageBreakdownSize(breakdown.totalAppManagedBytes, activeLocale, isRtl))
        if (breakdown.usableDiskBytes >= 0L) {
            StorageRow(Res.string.settings_storage_free, formatStorageBreakdownSize(breakdown.usableDiskBytes, activeLocale, isRtl))
        }
        if (breakdown.shouldSuggestVacuum) {
            Text(
                text = stringResource(Res.string.settings_storage_compact_hint, formatStorageBreakdownSize(breakdown.freelistBytes, activeLocale, isRtl)),
                color = DialbirdTextMuted,
                fontSize = 13.sp,
            )
        }
    }
}

@Composable
private fun StorageRow(label: StringResource, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(label), color = DialbirdTextMuted, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Text(value, color = DialbirdWhite, fontSize = 13.sp)
    }
}
