package com.dialbird.app.ui.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.sports.LeagueMeta
import com.dialbird.app.sports.MetroRegionConfig
import com.dialbird.app.ui.DialbirdSyncStatusGlyph
import com.dialbird.app.ui.settings.editorFieldColors
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

@Serializable
private data class OnboardingLeagueSlugRef(
    val league_key: String = "",
)

private val OnboardingJson = Json { ignoreUnknownKeys = true }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MarketsStep(
    firstFocus: FocusRequester,
    metros: List<MetroRegionConfig>,
    selectedRegions: Set<String>,
    selectedMetros: Set<String>,
    onToggleRegion: (String) -> Unit,
    onToggleMetro: (String) -> Unit,
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val regions = remember(metros) { metros.map { it.region }.filter { it.isNotBlank() }.distinct() }
    val filteredMetros = remember(metros, searchQuery) {
        val q = searchQuery.trim()
        if (q.isEmpty()) metros else metros.filter {
            it.displayName.contains(q, ignoreCase = true) ||
                it.region.contains(q, ignoreCase = true) ||
                it.cities.any { c -> c.contains(q, ignoreCase = true) }
        }
    }

    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 210.dp),
        contentPadding = PaddingValues(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(key = "markets_header", span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(Res.string.onboarding_markets_prompt),
                    color = DialbirdTextMuted,
                    fontSize = 13.sp,
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    regions.forEachIndexed { idx, reg ->
                        DialbirdActionPill(
                            label = DialbirdStringMappers.localizedRegionLabel(reg),
                            selected = reg in selectedRegions,
                            selectable = true,
                            role = Role.Checkbox,
                            focusRequester = if (idx == 0) firstFocus else null,
                        ) { onToggleRegion(reg) }
                    }
                }

                ClubhouseTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    label = { Text(stringResource(Res.string.onboarding_markets_search_label), color = DialbirdTextMuted, fontSize = 12.sp) },
                    singleLine = true,
                    colors = editorFieldColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 520.dp)
                        .then(if (regions.isEmpty()) Modifier.focusRequester(firstFocus) else Modifier),
                )
            }
        }
        if (filteredMetros.isEmpty()) item(key = "markets_empty", span = { GridItemSpan(maxLineSpan) }) {
            val emptyText = if (metros.isEmpty()) Res.string.onboarding_sports_data_unavailable else Res.string.onboarding_markets_empty
            Text(stringResource(emptyText), color = DialbirdTextMuted, modifier = Modifier.padding(vertical = 12.dp))
        }
        items(filteredMetros, key = { it.key }, contentType = { "metro_choice" }) { metro ->
            val isSelected = metro.key in selectedMetros
            SelectableChoiceTile(
                title = metro.displayName,
                subtitle = DialbirdStringMappers.localizedRegionLabel(metro.region),
                selected = isSelected,
                accentColor = DialbirdGold,
                onClick = { onToggleMetro(metro.key) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LeaguesStep(
    firstFocus: FocusRequester,
    leagues: List<LeagueMeta>,
    enabledLeagues: Set<String>,
    onToggleLeague: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClearAll: () -> Unit,
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 190.dp),
        contentPadding = PaddingValues(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        // Keep the prompt and bulk actions scrollable. A fixed header can consume
        // the entire viewport when large text and a short window are combined.
        item(span = { GridItemSpan(maxLineSpan) }) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = pluralStringResource(Res.plurals.onboarding_leagues_prompt, enabledLeagues.size, enabledLeagues.size),
                    color = DialbirdTextMuted,
                    fontSize = 13.sp,
                    modifier = Modifier.align(Alignment.CenterVertically),
                )
                if (leagues.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DialbirdActionPill(stringResource(Res.string.onboarding_leagues_select_all), onClick = onSelectAll)
                        DialbirdActionPill(stringResource(Res.string.common_clear), onClick = onClearAll)
                    }
                }
            }
        }

        if (leagues.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            Text(
                text = stringResource(Res.string.onboarding_sports_data_unavailable),
                color = DialbirdTextMuted,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        }

        items(leagues.size, key = { leagues[it].key }, contentType = { "league_choice" }) { idx ->
            val lg = leagues[idx]
            val localizedTitle = DialbirdStringMappers.localizedLeagueLabel(lg.key, lg.label)
            SelectableChoiceTile(
                title = localizedTitle,
                subtitle = "",
                selected = lg.key in enabledLeagues,
                accentColor = DialbirdLiveGreen,
                focusRequester = if (idx == 0) firstFocus else null,
                onClick = { onToggleLeague(lg.key) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TeamsStep(
    firstFocus: FocusRequester,
    state: MainUiState,
    onToggleTeam: (String, Boolean) -> Unit,
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var filterLeague by rememberSaveable { mutableStateOf<String?>(null) }

    // A checkbox changes the entity but not its membership. Reuse the parsed league index in that case.
    val memberships = remember(state.myTeamEntities) {
        state.myTeamEntities.associate { it.teamKey to it.leaguesJson }
    }
    val teamLeaguesByKey = remember(memberships) {
        memberships.mapValues { (_, raw) ->
            runCatching {
                OnboardingJson.decodeFromString<List<OnboardingLeagueSlugRef>>(raw)
                    .mapTo(HashSet()) { it.league_key }
            }.getOrDefault(emptySet())
        }
    }

    val leagueFallbackByKey = remember(state.availableLeagues) {
        state.availableLeagues.associate { it.key to it.label }
    }
    val availableTeamLeagueKeys = remember(state.availableLeagues, teamLeaguesByKey) {
        val presentKeys = teamLeaguesByKey.values.flatten().toSet()
        state.availableLeagues.map { it.key }.filter { it in presentKeys }
    }

    // Latch initial enabled state per league filter only after async team entities have loaded (P3-08).
    val initialEnabledKeys = remember(filterLeague, state.activeProfile.id, state.myTeamEntities.isNotEmpty()) {
        state.myTeamEntities.filter { it.enabled }.mapTo(HashSet()) { it.teamKey }
    }
    val filteredTeams = remember(state.myTeamEntities, searchQuery, filterLeague, teamLeaguesByKey, initialEnabledKeys) {
        val q = searchQuery.trim()
        state.myTeamEntities.filter { team ->
            val leagueOk = filterLeague == null || filterLeague in teamLeaguesByKey[team.teamKey].orEmpty()
            val queryOk = q.isEmpty() ||
                team.displayName.contains(q, ignoreCase = true) ||
                team.shortName.contains(q, ignoreCase = true) ||
                team.badgeCode.contains(q, ignoreCase = true)
            leagueOk && queryOk
        }.sortedWith(compareBy({ it.teamKey !in initialEnabledKeys }, { it.displayName }))
    }

    val enabledCount = remember(state.myTeamEntities) { state.myTeamEntities.count { it.enabled } }

    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 220.dp),
        contentPadding = PaddingValues(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(key = "teams_header", span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = pluralStringResource(Res.plurals.onboarding_teams_prompt, enabledCount, enabledCount),
                    color = DialbirdTextMuted,
                    fontSize = 13.sp,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ClubhouseTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        label = { Text(stringResource(Res.string.onboarding_teams_search_label), color = DialbirdTextMuted, fontSize = 12.sp) },
                        singleLine = true,
                        colors = editorFieldColors(),
                        modifier = Modifier.weight(1f).widthIn(max = 460.dp),
                    )
                }

                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.onboarding_teams_all_count, state.myTeamEntities.size),
                        selected = filterLeague == null,
                        selectable = true,
                        focusRequester = firstFocus,
                    ) {
                        filterLeague = null
                    }
                    availableTeamLeagueKeys.forEach { key ->
                        val fallback = leagueFallbackByKey[key] ?: key.uppercase()
                        val lbl = DialbirdStringMappers.localizedLeagueLabel(key, fallback)
                        DialbirdActionPill(lbl, selected = filterLeague == key, selectable = true) { filterLeague = key }
                    }
                }
            }
        }
        if (filteredTeams.isEmpty()) item(key = "teams_empty", span = { GridItemSpan(maxLineSpan) }) {
            val emptyText = if (state.myTeamEntities.isEmpty()) Res.string.onboarding_sports_data_unavailable else Res.string.onboarding_teams_empty
            Text(stringResource(emptyText), color = DialbirdTextMuted, modifier = Modifier.padding(vertical = 12.dp))
        }
        items(filteredTeams, key = { it.teamKey }, contentType = { "choice_tile" }) { team ->
            val leagueKeys = teamLeaguesByKey[team.teamKey].orEmpty()
            val resolvedSubtitle = if (leagueKeys.isEmpty()) {
                team.badgeCode
            } else {
                leagueKeys.mapNotNull { key ->
                    val fallback = leagueFallbackByKey[key] ?: return@mapNotNull null
                    DialbirdStringMappers.localizedLeagueLabel(key, fallback)
                }.joinToString(" · ").ifBlank { team.badgeCode }
            }
            SelectableChoiceTile(
                title = team.displayName,
                subtitle = resolvedSubtitle,
                selected = team.enabled,
                accentColor = DialbirdGold,
                onClick = { onToggleTeam(team.teamKey, !team.enabled) },
            )
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun PlaylistStep(
    firstFocus: FocusRequester,
    onRecordTriggerFocus: (FocusRequester) -> Unit,
    isTvDevice: Boolean,
    sources: List<PlaylistSourceEntity>,
    isSyncing: Boolean,
    onAddXtream: () -> Unit,
    onAddM3u: () -> Unit,
    onAddPortal: () -> Unit,
    onAddHdHomeRun: () -> Unit,
    onAddDispatcharr: () -> Unit,
    onStartQr: () -> Unit,
    onImportFromTv: () -> Unit,
) {
    val xtreamFocus = remember { FocusRequester() }
    val m3uFocus = remember { FocusRequester() }
    val portalFocus = remember { FocusRequester() }
    val hdhrFocus = remember { FocusRequester() }
    val dispatcharrFocus = remember { FocusRequester() }
    val qrFocus = remember { FocusRequester() }
    val cloneFocus = remember { FocusRequester() }
    val effectiveQrFocus = if (isTvDevice) firstFocus else qrFocus
    val effectiveXtreamFocus = if (isTvDevice) xtreamFocus else firstFocus

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(if (isTvDevice) Res.string.onboarding_playlist_prompt_tv else Res.string.onboarding_playlist_prompt_handheld),
            color = DialbirdTextMuted,
            fontSize = 13.sp,
        )

        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (isTvDevice) {
                DialbirdActionPill(
                    label = stringResource(Res.string.onboarding_scan_qr),
                    selected = true,
                    accentTint = DialbirdGold,
                    focusRequester = effectiveQrFocus,
                    onClick = { onRecordTriggerFocus(effectiveQrFocus); onStartQr() },
                )
            }
            DialbirdActionPill(
                label = stringResource(Res.string.onboarding_add_xtream),
                selected = !isTvDevice,
                accentTint = DialbirdGold,
                focusRequester = effectiveXtreamFocus,
                onClick = { onRecordTriggerFocus(effectiveXtreamFocus); onAddXtream() },
            )
            DialbirdActionPill(
                label = stringResource(if (isTvDevice) Res.string.onboarding_add_m3u_tv else Res.string.onboarding_add_m3u_handheld),
                selected = false,
                accentTint = DialbirdLiveGreen,
                focusRequester = m3uFocus,
                onClick = { onRecordTriggerFocus(m3uFocus); onAddM3u() },
            )
        }

        Spacer(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))

        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            DialbirdActionPill(
                label = stringResource(Res.string.onboarding_add_stalker),
                focusRequester = portalFocus,
                onClick = { onRecordTriggerFocus(portalFocus); onAddPortal() },
            )
            DialbirdActionPill(
                label = stringResource(Res.string.onboarding_add_hdhomerun),
                focusRequester = hdhrFocus,
                onClick = { onRecordTriggerFocus(hdhrFocus); onAddHdHomeRun() },
            )
            DialbirdActionPill(
                label = stringResource(Res.string.onboarding_add_dispatcharr),
                focusRequester = dispatcharrFocus,
                onClick = { onRecordTriggerFocus(dispatcharrFocus); onAddDispatcharr() },
            )
            if (!isTvDevice) {
                DialbirdActionPill(
                    label = stringResource(Res.string.onboarding_scan_qr),
                    selected = false,
                    focusRequester = effectiveQrFocus,
                    onClick = { onRecordTriggerFocus(effectiveQrFocus); onStartQr() },
                )
            }
            DialbirdActionPill(
                label = stringResource(Res.string.tv_clone_import_btn),
                selected = false,
                focusRequester = cloneFocus,
                onClick = { onRecordTriggerFocus(cloneFocus); onImportFromTv() },
            )
        }

        if (sources.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            Text(stringResource(Res.string.onboarding_configured_sources, sources.size), color = DialbirdWhite, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            sources.forEach { src ->
                val status = onboardingSourceStatus(isSyncing, src.lastSyncError, src.lastSyncEpochSec)
                val statusColor = when (status) {
                    OnboardingSourceStatus.SYNCING -> DialbirdGold
                    OnboardingSourceStatus.ERROR -> DialbirdRose
                    OnboardingSourceStatus.PENDING -> DialbirdTextMuted
                    OnboardingSourceStatus.OK -> DialbirdLiveGreen
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(OnboardingChoiceTileShape)
                        .background(DialbirdCardSurface)
                        .border(1.dp, if (status == OnboardingSourceStatus.ERROR) DialbirdRose.copy(alpha = 0.55f) else DialbirdCardDivider, OnboardingChoiceTileShape)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (status == OnboardingSourceStatus.SYNCING) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(12.dp),
                                color = statusColor,
                                strokeWidth = 2.dp,
                            )
                        } else {
                            // Shape-differentiated status glyph instead of a color-only dot (P3-08).
                            DialbirdSyncStatusGlyph(
                                isSyncing = false,
                                hasError = status == OnboardingSourceStatus.ERROR,
                                hasEnabledSources = status == OnboardingSourceStatus.OK,
                                tint = statusColor,
                                size = 10.dp,
                            )
                        }
                        val typeLabel = stringResource(DialbirdStringMappers.sourceTypeLabelRes(SourceType.fromString(src.sourceType)))
                        Text(
                            text = src.name,
                            color = DialbirdWhite,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        DialbirdMetadataTag(
                            text = if (status == OnboardingSourceStatus.SYNCING) {
                                stringResource(Res.string.common_syncing)
                            } else {
                                pluralStringResource(Res.plurals.onboarding_source_channels, src.lastSyncChannelCount, typeLabel, src.lastSyncChannelCount)
                            },
                            tint = statusColor,
                        )
                    }
                    if (status == OnboardingSourceStatus.ERROR) {
                        Text(
                            text = stringResource(Res.string.common_error_prefix, src.lastSyncError.trim()),
                            color = DialbirdRose,
                            fontSize = 12.sp,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
