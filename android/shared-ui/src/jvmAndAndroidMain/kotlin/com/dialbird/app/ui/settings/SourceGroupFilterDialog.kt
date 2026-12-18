package com.dialbird.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.SourceGroupFilter
import com.dialbird.app.data.ingest.SourceGroupSummary
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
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
    var selectedKeys by remember(source.id, source.includedGroupsJson) {
        mutableStateOf(SourceGroupFilter.parseAllowedKeys(source.includedGroupsJson))
    }
    val displayByKey = remember(groups) { groups.associate { SourceGroupFilter.normalizeKey(it.groupName) to it.groupName } }
    val importAllFocus = remember { FocusRequester() }

    LaunchedEffect(source.id) {
        loading = true
        loadError = null
        val res = runSuspendCatching { onLoadGroups() }
        res.onSuccess { list ->
            groups = list
            loading = false
        }.onFailure {
            loadError = getString(Res.string.source_groups_load_failed)
            loading = false
        }
    }

    // P2-11: Deduplicate by normalized group key so LazyColumn row keys remain stable across filtering.
    val filtered = remember(groups, search) {
        val q = search.trim()
        val matching = if (q.isEmpty()) groups else groups.filter { it.groupName.contains(q, ignoreCase = true) }
        val seen = HashSet<String>(matching.size)
        matching.mapNotNull { g ->
            val key = SourceGroupFilter.normalizeKey(g.groupName)
            if (seen.add(key)) key to g else null
        }
    }

    val exceedsGroupLimit = selectedKeys.size > SourceGroupFilter.MAX_ALLOWED_GROUPS

    AdaptiveDialogScaffold(
        title = stringResource(Res.string.source_groups_dialog_title, source.name),
        onDismissRequest = onDismiss,
        maxWidth = 600.dp,
        initialFocusRequester = importAllFocus,
        footer = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DialbirdActionPill(stringResource(Res.string.common_cancel), onClick = onDismiss)
                DialbirdActionPill(
                    label = stringResource(Res.string.source_groups_save_sync),
                    selected = true,
                    accentTint = DialbirdGold,
                    enabled = !loading && !exceedsGroupLimit,
                ) {
                    val chosenDisplay = selectedKeys.map { displayByKey[it] ?: it }
                    onSaveGroups(chosenDisplay)
                    onDismiss()
                }
            }
        },
    ) {
        Text(
            text = if (selectedKeys.isEmpty()) {
                stringResource(Res.string.source_groups_dialog_all_subtitle)
            } else {
                pluralStringResource(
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
                text = "Maximum ${SourceGroupFilter.MAX_ALLOWED_GROUPS} groups can be selected individually (${selectedKeys.size} selected). Use Import all or deselect some groups.",
                color = DialbirdRose,
                fontSize = 12.sp,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        ClubhouseTextField(
            value = search,
            onValueChange = { search = it },
            label = { Text(stringResource(Res.string.source_groups_search_label)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            DialbirdActionPill(
                label = stringResource(Res.string.source_groups_import_all),
                selected = selectedKeys.isEmpty(),
                accentTint = DialbirdGold,
                focusRequester = importAllFocus,
            ) { selectedKeys = emptySet() }
            if (filtered.isNotEmpty()) {
                DialbirdActionPill(stringResource(Res.string.source_groups_select_visible)) {
                    selectedKeys = selectedKeys + filtered.map { it.first }
                }
            }
        }
        when {
            loading -> Text(stringResource(Res.string.source_groups_loading), color = DialbirdTextMuted, fontSize = 13.sp)
            loadError != null -> Text(
                loadError.orEmpty(),
                color = DialbirdRose,
                fontSize = 13.sp,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            filtered.isEmpty() -> Text(stringResource(Res.string.source_groups_empty), color = DialbirdTextMuted, fontSize = 13.sp)
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(filtered, key = { it.first }, contentType = { "source_group" }) { (key, g) ->
                        val isSelected = key in selectedKeys
                        DialbirdActionPill(
                            label = "${g.groupName} (${g.channelCount})",
                            selected = isSelected,
                            selectable = true,
                            role = Role.Checkbox,
                            accentTint = DialbirdGold,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            selectedKeys = if (isSelected) selectedKeys - key else selectedKeys + key
                        }
                    }
                }
            }
        }
    }
}
