package com.dialbird.app.ui.guide

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.GuideSearchTime
import com.dialbird.app.SavedGuideSearch
import com.dialbird.app.SavedGuideSearches
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdCheckGlyph
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SavedGuideSearchDialog(
    searches: SavedGuideSearches,
    owner: String,
    term: String,
    selected: SavedGuideSearch?,
    onRun: (SavedGuideSearch) -> Unit,
    onRemoved: () -> Unit,
    onDismiss: () -> Unit,
) {
    val entries = remember(owner) { searches.list(owner) }
    var draft by remember(owner) { mutableStateOf(selected ?: SavedGuideSearch("", term.take(100))) }
    var failed by remember { mutableStateOf(false) }
    val first = remember { FocusRequester() }
    val replacing = entries.firstOrNull { it.name.equals(draft.name.trim(), ignoreCase = true) }
    val full = entries.size >= SavedGuideSearches.MAX_COUNT && replacing == null
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.guide_saved_searches),
        onDismissRequest = onDismiss,
        initialFocusRequester = first,
        footer = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (replacing != null && replacing == selected) {
                    DialbirdActionPill(stringResource(Res.string.common_delete), accentTint = DialbirdRose) {
                        if (searches.remove(owner, replacing)) onRemoved() else failed = true
                    }
                }
                DialbirdActionPill(
                    stringResource(if (replacing != null) Res.string.guide_search_update else Res.string.common_save),
                    enabled = draft.valid() && !full,
                    selected = true,
                ) {
                    if (searches.save(owner, draft)) onRun(searches.list(owner).firstOrNull() ?: return@DialbirdActionPill)
                    else failed = true
                }
            }
        },
    ) {
        Column(
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (entries.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    entries.forEachIndexed { index, entry ->
                        DialbirdActionPill(
                            entry.name, selected = selected == entry, focusRequester = if (index == 0) first else null,
                        ) { if (searches.allowed(owner)) onRun(entry) }
                    }
                }
            }
            ClubhouseTextField(
                value = draft.name, onValueChange = { draft = draft.copy(name = it.take(40)) },
                label = { SavedSearchLabel(stringResource(Res.string.guide_search_name)) }, singleLine = true,
                modifier = Modifier.fillMaxWidth().then(if (entries.isEmpty()) Modifier.focusRequester(first) else Modifier),
            )
            ClubhouseTextField(
                value = draft.query, onValueChange = { draft = draft.copy(query = it.take(100)) },
                label = { SavedSearchLabel(stringResource(Res.string.guide_search_input_label)) }, singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            ClubhouseTextField(
                value = draft.category, onValueChange = { draft = draft.copy(category = it.take(40)) },
                label = { SavedSearchLabel(stringResource(Res.string.guide_search_category)) }, singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (time in GuideSearchTime.entries) {
                    val label = when (time) {
                        GuideSearchTime.ANY -> Res.string.guide_search_any_time
                        GuideSearchTime.WEEKNIGHTS -> Res.string.guide_search_weeknights
                        GuideSearchTime.WEEKENDS -> Res.string.guide_search_weekends
                    }
                    DialbirdActionPill(stringResource(label), selected = draft.time == time, selectable = true) {
                        draft = draft.copy(time = time)
                    }
                }
            }
            DialbirdActionPill(
                label = stringResource(Res.string.guide_search_skip_dvr),
                selected = draft.excludeRecorded,
                role = Role.Checkbox,
                modifier = Modifier.semantics { toggleableState = ToggleableState(draft.excludeRecorded) },
                leadingIcon = { tint ->
                    if (draft.excludeRecorded) DialbirdCheckGlyph(tint = tint, size = 12.dp)
                    else Spacer(Modifier.size(12.dp))
                },
            ) { draft = draft.copy(excludeRecorded = !draft.excludeRecorded) }
            Text(
                stringResource(when {
                    failed -> Res.string.guide_search_error
                    full -> Res.string.guide_search_full
                    else -> Res.string.guide_search_info
                }),
                color = if (failed) DialbirdRose else DialbirdTextMuted,
                fontSize = 12.sp,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

@Composable
private fun SavedSearchLabel(text: String) {
    Text(text, color = DialbirdTextMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
}
