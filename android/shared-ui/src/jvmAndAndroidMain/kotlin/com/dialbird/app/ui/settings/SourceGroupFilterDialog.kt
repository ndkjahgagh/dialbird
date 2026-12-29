package com.dialbird.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.ingest.SourceGroupSummary
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.rememberPlatformDialogBoundsPx
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SourceGroupFilterDialog(
    source: PlaylistSourceEntity,
    onLoadGroups: suspend () -> List<SourceGroupSummary>,
    onSaveGroups: (Collection<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    var loading by remember(source.id) { mutableStateOf(true) }
    var loadError by remember(source.id) { mutableStateOf<String?>(null) }
    var groups by remember(source.id) { mutableStateOf<List<SourceGroupSummary>>(emptyList()) }
    var search by remember(source.id) { mutableStateOf("") }
    val corruptFilter = remember(source.includedGroupsJson) { SourceGroupFilter.isCorruptFilter(source.includedGroupsJson) }
    val saved = remember(source.id, source.includedGroupsJson) {
        if (corruptFilter) emptyMap()
        else SourceGroupFilter.parseDisplayGroups(source.includedGroupsJson).associateBy(SourceGroupFilter::normalizeKey)
    }
    // An empty selection is incomplete. Only an explicit Import All may clear the saved filter.
    var selectedKeys by remember(source.id, saved) { mutableStateOf(saved.keys.toSet()) }
    var importAll by remember(source.id, saved) { mutableStateOf(false) }
    var attempt by remember(source.id) { mutableIntStateOf(0) }
    val cancelFocus = remember { FocusRequester() }

    LaunchedEffect(source.id, attempt) {
        loading = true
        loadError = null
        val res = runSuspendCatching { onLoadGroups() }
        res.onSuccess { list ->
            groups = list
            // A2: For an already-imported source with no saved filter, everything is imported so show
            // all rows visually ON without altering a brand-new draft picker's explicit choice flow.
            if (saved.isEmpty() && !corruptFilter && source.lastSyncEpochSec > 0L && list.isNotEmpty()) {
                importAll = true
            }
            loading = false
        }.onFailure {
            loadError = getString(Res.string.source_groups_load_failed)
            loading = false
        }
    }

    val available = remember(groups) { groups.associateBy { SourceGroupFilter.normalizeKey(it.groupName) } }
    // Keep previously selected groups visible and removable if a provider temporarily omits them.
    val rows = remember(available, saved) {
        buildMap {
            saved.forEach { (key, name) ->
                if (key !in available) put(key, SourceGroupSummary(name, -1))
            }
            putAll(available)
        }
    }
    val filtered = remember(rows, search) {
        val q = search.trim()
        rows.keys.filter { q.isEmpty() || rows.getValue(it).groupName.contains(q, ignoreCase = true) }
    }
    val loaded = !loading && loadError == null && available.isNotEmpty()
    // Clearing a saved filter does not require discovery. A new source still needs a successful load.
    val canImportAll = loaded || (!loading && (saved.isNotEmpty() || corruptFilter))
    val exceedsGroupLimit = selectedKeys.size > SourceGroupFilter.MAX_ALLOWED_GROUPS
    val canSave = if (importAll) canImportAll else loaded && !exceedsGroupLimit && selectedKeys.any { it in available }

    fun select(keys: Set<String>) {
        importAll = false
        selectedKeys = keys
    }

    // A pinned heading and a wrapping footer can leave less than one touch target
    // above the keyboard. Keep Cancel and Save pinned, and scroll the heading with
    // the existing summary so the search field retains its lazy item key and focus.
    val title = stringResource(Res.string.source_groups_dialog_title, source.name)
    val windowHeight = rememberPlatformDialogBoundsPx().second
    val insets = WindowInsets.safeDrawing
    val inlineHeading = with(LocalDensity.current) {
        (windowHeight - insets.getTop(this) - insets.getBottom(this)).toDp() < 260.dp
    }

    AdaptiveDialogScaffold(
        title = title.takeUnless { inlineHeading },
        onDismissRequest = onDismiss,
        maxWidth = 600.dp,
        initialFocusRequester = cancelFocus,
        footer = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(stringResource(Res.string.common_cancel), focusRequester = cancelFocus, onClick = onDismiss)
                DialbirdActionPill(
                    label = stringResource(Res.string.source_groups_save_sync),
                    selected = true,
                    accentTint = DialbirdGold,
                    enabled = canSave,
                ) {
                    val chosenDisplay = selectedKeys.map { rows.getValue(it).groupName }
                    onSaveGroups(chosenDisplay)
                    onDismiss()
                }
            }
        },
    ) {
        // One scrolling column keeps Search, bulk actions and results in the same
        // focus traversal even when the IME leaves only one row of usable height.
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item(key = "summary") {
                if (inlineHeading) {
                    Text(
                        text = title,
                        color = DialbirdWhite,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                Text(
                    text = when {
                        importAll -> stringResource(Res.string.source_groups_dialog_all_subtitle)
                        selectedKeys.isEmpty() -> stringResource(Res.string.source_groups_choose_hint)
                        else -> pluralStringResource(
                            Res.plurals.source_groups_dialog_filtered_subtitle_plural,
                            selectedKeys.size,
                            selectedKeys.size,
                        )
                    },
                    color = DialbirdTextMuted,
                    fontSize = 13.sp,
                )
                if (exceedsGroupLimit) {
                    Text(
                        text = stringResource(Res.string.source_groups_limit, SourceGroupFilter.MAX_ALLOWED_GROUPS, selectedKeys.size),
                        color = DialbirdRose,
                        fontSize = 12.sp,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
            item(key = "search") {
                ClubhouseTextField(
                    value = search,
                    onValueChange = { search = it },
                    label = { Text(stringResource(Res.string.source_groups_search_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            item(key = "actions") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.source_groups_import_all),
                        selected = importAll,
                        accentTint = DialbirdGold,
                        enabled = canImportAll,
                    ) {
                        selectedKeys = emptySet()
                        importAll = true
                    }
                    if (loaded && filtered.isNotEmpty()) {
                        DialbirdActionPill(stringResource(Res.string.source_groups_select_visible), enabled = !importAll) {
                            select(selectedKeys + filtered.filter { it in available })
                        }
                        DialbirdActionPill(
                            stringResource(Res.string.source_groups_deselect_visible),
                            enabled = importAll || filtered.any { it in selectedKeys },
                        ) {
                            val visibleSet = filtered.toSet()
                            select(if (importAll) available.keys - visibleSet else selectedKeys - visibleSet)
                        }
                    }
                }
            }
            when {
                loading -> item(key = "loading") {
                    Text(stringResource(Res.string.source_groups_loading), color = DialbirdTextMuted, fontSize = 13.sp)
                    Text(
                        text = stringResource(Res.string.source_groups_true_state_hint),
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                    )
                }
                !loaded -> item(key = "unavailable") {
                    Text(
                        loadError ?: stringResource(Res.string.source_groups_empty),
                        color = DialbirdRose,
                        fontSize = 13.sp,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    DialbirdActionPill(stringResource(Res.string.common_retry)) {
                        select(saved.keys.toSet())
                        attempt++
                    }
                    Text(
                        text = stringResource(Res.string.source_groups_true_state_hint),
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                    )
                }
                filtered.isEmpty() -> item(key = "empty") {
                    Text(stringResource(Res.string.source_groups_empty), color = DialbirdTextMuted, fontSize = 13.sp)
                    Text(
                        text = stringResource(Res.string.source_groups_true_state_hint),
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                    )
                }
                else -> {
                    items(filtered, key = { "group:$it" }, contentType = { "source_group" }) { key ->
                        val g = rows.getValue(key)
                        val isSelected = importAll || key in selectedKeys
                        DialbirdActionPill(
                            label = when {
                                key !in available -> stringResource(Res.string.source_groups_unavailable, g.groupName)
                                g.channelCount < 0 -> g.groupName
                                else -> "${g.groupName} (${g.channelCount})"
                            },
                            selected = isSelected,
                            selectable = true,
                            role = Role.Checkbox,
                            accentTint = DialbirdGold,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            select(
                                when {
                                    importAll -> available.keys - key
                                    isSelected -> selectedKeys - key
                                    else -> selectedKeys + key
                                },
                            )
                        }
                    }
                    item(key = "source_groups_true_state_hint", contentType = "hint") {
                        Text(
                            text = stringResource(Res.string.source_groups_true_state_hint),
                            color = DialbirdTextMuted,
                            fontSize = 12.sp,
                        )
                    }
                }
            }
        }
    }
}
