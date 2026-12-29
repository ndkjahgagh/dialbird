package com.dialbird.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.mapping.TitleOptimizer
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CountryFilterDialog(
    selectedCountries: Set<String>,
    includeUntagged: Boolean,
    mode: CountryFilterMode,
    allEnabledChannels: List<ChannelEntity>,
    onToggleCountry: (String) -> Unit,
    onClearAll: () -> Unit,
    onIncludeUntaggedChanged: (Boolean) -> Unit,
    onModeChanged: (CountryFilterMode) -> Unit,
    onDismiss: () -> Unit,
) {
    var search by remember { mutableStateOf("") }
    val detectedCountries by produceState(
        initialValue = emptyList<Pair<String, Int>>(),
        key1 = allEnabledChannels,
    ) {
        value = withContext(Dispatchers.Default) {
            CountryChannelFilter.discoverCatalogCountries(allEnabledChannels)
        }
    }
    val detectedCodes = remember(detectedCountries) { detectedCountries.map { it.first }.toSet() }
    val filteredLists by produceState(
        initialValue = detectedCountries to CountryChannelFilter.POPULAR_COUNTRIES.filter { it.code !in detectedCodes },
        key1 = detectedCountries,
        key2 = detectedCodes,
        key3 = search,
    ) {
        val q = search.trim()
        if (q.isEmpty()) {
            value = detectedCountries to CountryChannelFilter.POPULAR_COUNTRIES.filter { it.code !in detectedCodes }
            return@produceState
        }
        delay(120L)
        value = withContext(Dispatchers.Default) {
            val det = detectedCountries.filter { (code, _) ->
                code.contains(q, ignoreCase = true) || CountryChannelFilter.labelForCode(code).contains(q, ignoreCase = true)
            }
            val pop = CountryChannelFilter.POPULAR_COUNTRIES
                .filter { it.code !in detectedCodes }
                .filter { preset ->
                    preset.code.contains(q, ignoreCase = true) || preset.label.contains(q, ignoreCase = true)
                }
            det to pop
        }
    }
    val (filteredDetected, filteredPopular) = filteredLists
    val firstFocus = remember { FocusRequester() }
    val chipAccentTint = if (mode == CountryFilterMode.EXCLUDE_SELECTED) DialbirdRose else DialbirdGold

    AdaptiveDialogScaffold(
        title = stringResource(Res.string.settings_country_filter_title),
        onDismissRequest = onDismiss,
        maxWidth = 640.dp,
        initialFocusRequester = firstFocus,
    ) {
        // P2-11: Virtualized LazyColumn + debounced background filtering prevents frame drops on large catalogs.
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "country_controls") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.settings_country_filter_mode_include),
                            selected = mode == CountryFilterMode.INCLUDE_ONLY,
                            accentTint = DialbirdGold,
                            selectable = true,
                            role = Role.RadioButton,
                            focusRequester = firstFocus,
                            onClick = { onModeChanged(CountryFilterMode.INCLUDE_ONLY) },
                        )
                        DialbirdActionPill(
                            label = stringResource(Res.string.settings_country_filter_mode_exclude),
                            selected = mode == CountryFilterMode.EXCLUDE_SELECTED,
                            accentTint = DialbirdGold,
                            selectable = true,
                            role = Role.RadioButton,
                            onClick = { onModeChanged(CountryFilterMode.EXCLUDE_SELECTED) },
                        )
                    }
                    Text(
                        text = stringResource(
                            if (mode == CountryFilterMode.EXCLUDE_SELECTED) {
                                Res.string.settings_country_filter_dialog_subtitle_exclude
                            } else {
                                Res.string.settings_country_filter_dialog_subtitle
                            },
                        ),
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.settings_country_filter_all),
                            selected = selectedCountries.isEmpty(),
                            accentTint = DialbirdGold,
                            selectable = true,
                            onClick = onClearAll,
                        )
                    }
                    if (mode == CountryFilterMode.INCLUDE_ONLY) {
                        SettingToggleRow(
                            title = stringResource(Res.string.settings_country_filter_include_untagged_title),
                            subtitle = stringResource(Res.string.settings_country_filter_include_untagged_subtitle),
                            checked = includeUntagged,
                            onCheckedChange = onIncludeUntaggedChanged,
                        )
                    }
                    ClubhouseTextField(
                        value = search,
                        onValueChange = { search = it },
                        label = { Text(stringResource(Res.string.settings_country_filter_search_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            if (filteredDetected.isNotEmpty()) {
                item(key = "country_detected_hdr") {
                    Text(
                        text = stringResource(Res.string.settings_country_filter_detected_header),
                        color = DialbirdWhite,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 4.dp).semantics { heading() },
                    )
                }
                items(
                    items = filteredDetected,
                    key = { "det_${it.first}" },
                    contentType = { "country_row" },
                ) { (code, count) ->
                    val isSelected = code in selectedCountries
                    DialbirdActionPill(
                        label = stringResource(
                            Res.string.settings_country_filter_chip_count,
                            CountryChannelFilter.labelForCode(code),
                            count,
                        ),
                        selected = isSelected,
                        selectable = true,
                        role = Role.Checkbox,
                        accentTint = chipAccentTint,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { onToggleCountry(code) },
                    )
                }
            }
            if (filteredPopular.isNotEmpty()) {
                item(key = "country_popular_hdr") {
                    Text(
                        text = stringResource(Res.string.settings_country_filter_popular_header),
                        color = DialbirdWhite,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 4.dp).semantics { heading() },
                    )
                }
                items(
                    items = filteredPopular,
                    key = { "pop_${it.code}" },
                    contentType = { "country_row" },
                ) { preset ->
                    val isSelected = preset.code in selectedCountries
                    DialbirdActionPill(
                        label = preset.label,
                        selected = isSelected,
                        selectable = true,
                        role = Role.Checkbox,
                        accentTint = chipAccentTint,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { onToggleCountry(preset.code) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TitleOptimizerWordsDialog(
    words: List<String>,
    onSaveWords: (List<String>) -> Unit,
    onResetDefaults: () -> Unit,
    onDismiss: () -> Unit,
) {
    var draftWord by remember { mutableStateOf("") }
    var confirmReset by remember { mutableStateOf(false) }
    val firstFocus = remember { FocusRequester() }
    val resetFocus = remember { FocusRequester() }
    val isTv = LocalIsTvDevice.current

    RestoreFocusOnOverlayDismiss(
        overlayOpen = confirmReset,
        restoreTarget = resetFocus,
        fallbackTarget = firstFocus,
        enabled = isTv,
    )

    AdaptiveDialogScaffold(
        title = stringResource(Res.string.settings_title_optimizer_dialog_title),
        onDismissRequest = onDismiss,
        maxWidth = 620.dp,
        initialFocusRequester = firstFocus,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(Res.string.settings_title_optimizer_dialog_subtitle),
                color = DialbirdTextMuted,
                fontSize = 12.sp,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ClubhouseTextField(
                    value = draftWord,
                    onValueChange = { if (it.length <= TitleOptimizer.MAX_WORD_LENGTH) draftWord = it },
                    label = { Text(stringResource(Res.string.settings_title_optimizer_add_label)) },
                    singleLine = true,
                    modifier = Modifier.weight(1f).focusRequester(firstFocus),
                )
                val trimmedDraft = draftWord.trim()
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_title_optimizer_add_btn),
                    accentTint = DialbirdLiveGreen,
                    enabled = trimmedDraft.isNotEmpty(),
                    onClick = {
                        if (trimmedDraft.isNotEmpty()) {
                            onSaveWords(words + trimmedDraft)
                            draftWord = ""
                        }
                    },
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                words.forEach { token ->
                    DialbirdActionPill(
                        label = "$token ✕",
                        contentDescription = stringResource(Res.string.settings_remove_token_a11y, token),
                        accentTint = DialbirdRose,
                        onClick = { onSaveWords(words.filterNot { it.equals(token, ignoreCase = true) }) },
                    )
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DialbirdActionPill(
                    label = stringResource(Res.string.settings_title_optimizer_reset_btn),
                    accentTint = DialbirdGold,
                    focusRequester = resetFocus,
                    onClick = { confirmReset = true },
                )
            }
        }
    }

    if (confirmReset) {
        DialbirdConfirmDialog(
            title = stringResource(Res.string.settings_title_optimizer_reset_btn),
            body = stringResource(Res.string.settings_title_optimizer_reset_confirm),
            confirmLabel = stringResource(Res.string.settings_title_optimizer_reset_btn),
            cancelLabel = stringResource(Res.string.common_cancel),
            destructive = true,
            onConfirm = {
                confirmReset = false
                onResetDefaults()
            },
            onDismiss = { confirmReset = false },
        )
    }
}
