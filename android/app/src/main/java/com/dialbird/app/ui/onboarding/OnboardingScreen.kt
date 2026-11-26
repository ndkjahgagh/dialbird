package com.dialbird.app.ui.onboarding

import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.dialbird.app.R
import com.dialbird.app.i18n.DialbirdStringMappers
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.BoxWithConstraints
import com.dialbird.app.ui.settings.PrivacyPolicyDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.BackHandler
import com.dialbird.app.MainUiState
import com.dialbird.app.MainViewModel
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.sports.LeagueMeta
import com.dialbird.app.sports.MetroRegionConfig
import com.dialbird.app.ui.settings.LanSetupModal
import com.dialbird.app.ui.settings.SourceEditorDialog
import com.dialbird.app.ui.settings.SourceEditorTarget
import com.dialbird.app.ui.settings.TvCloneImportDialog
import com.dialbird.app.ui.settings.editorFieldColors
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.PlexActionPill
import com.dialbird.app.ui.theme.PlexAtmosphericBackdrop
import com.dialbird.app.ui.theme.PlexBorderSubtle
import com.dialbird.app.ui.theme.PlexCardSurface
import com.dialbird.app.ui.theme.PlexCardSurfaceFocused
import com.dialbird.app.ui.theme.PlexGold
import com.dialbird.app.ui.theme.PlexInk
import com.dialbird.app.ui.theme.PlexLiveGreen
import com.dialbird.app.ui.theme.PlexTextMuted
import com.dialbird.app.ui.theme.PlexTextSubtle
import com.dialbird.app.ui.theme.PlexWhite
import com.dialbird.app.ui.theme.isConfirmKey
import com.dialbird.app.ui.theme.parseHexColor
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import android.view.KeyEvent

@Serializable
private data class OnboardingLeagueSlugRef(
    val league_key: String = "",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OnboardingScreen(
    state: MainUiState,
    viewModel: MainViewModel,
) {
    var step by remember(state.onboardingInitialStep) {
        mutableIntStateOf(state.onboardingInitialStep.coerceIn(0, 4))
    }
    var editorTarget by remember { mutableStateOf<SourceEditorTarget?>(null) }
    var showTvCloneImport by remember { mutableStateOf(false) }
    var showPrivacy by remember { mutableStateOf(false) }
    var hadPrivacyOpen by remember { mutableStateOf(false) }
    val primaryFocus = remember { FocusRequester() }
    val privacyFocus = remember { FocusRequester() }
    LaunchedEffect(showPrivacy) {
        if (showPrivacy) {
            hadPrivacyOpen = true
        } else if (hadPrivacyOpen && state.isTvDevice) {
            hadPrivacyOpen = false
            androidx.compose.runtime.withFrameNanos { }
            runCatching { privacyFocus.requestFocus() }
        }
    }

    BackHandler(enabled = step > 0 || state.onboardingCanDismiss) {
        if (step > 0) {
            step -= 1
        } else if (state.onboardingCanDismiss) {
            viewModel.finishOnboarding()
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        val shortWindow = maxHeight < 420.dp
        val editingShortWindow = shortWindow && WindowInsets.ime.getBottom(LocalDensity.current) > 0
        val safeX = if (state.isTvDevice) maxWidth * 0.05f else 14.dp
        val safeY = if (state.isTvDevice) maxHeight * 0.05f else if (shortWindow) 2.dp else 12.dp
        PlexAtmosphericBackdrop(
            primary = Color(0xFF14243B),
            accent = PlexGold,
            modifier = Modifier.fillMaxSize(),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = safeX, vertical = safeY),
            verticalArrangement = Arrangement.spacedBy(if (shortWindow) 2.dp else 10.dp),
        ) {
            // Header & Step Indicator
            if (!editingShortWindow) Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = stringResource(R.string.onboarding_step_indicator, step + 1, 5),
                        color = com.dialbird.app.ui.theme.PlexAccentText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = stringResource(
                            when (step) {
                                0 -> R.string.onboarding_title_welcome
                                1 -> R.string.onboarding_title_local_stations
                                2 -> R.string.onboarding_title_sports_leagues
                                3 -> R.string.onboarding_title_favorite_teams
                                else -> R.string.onboarding_title_connect_provider
                            }
                        ),
                        color = PlexWhite,
                        fontSize = if (state.isTvDevice) 26.sp else if (shortWindow) 17.sp else 22.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }

                if (state.onboardingCanDismiss || step in 1..3) {
                    PlexActionPill(stringResource(R.string.onboarding_skip_setup), selected = false) {
                        viewModel.finishOnboarding()
                    }
                }
            }

            // Progress Bar
            if (!editingShortWindow) Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (i in 0..4) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(if (i <= step) PlexGold else PlexBorderSubtle)
                    )
                }
            }

            // Step Body
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (step) {
                    0 -> WelcomeStep(
                        appLanguageTag = state.appLanguageTag,
                        onSelectLanguage = viewModel::setAppLanguage,
                        privacyFocus = privacyFocus,
                        onPrivacy = { showPrivacy = true },
                    )
                    1 -> MarketsStep(
                        continueFocus = primaryFocus.takeIf { state.isTvDevice },
                        metros = state.availableMetros,
                        selectedRegions = state.selectedRegions,
                        selectedMetros = state.selectedMetros,
                        onToggleRegion = { viewModel.toggleRegionSelection(it) },
                        onToggleMetro = { viewModel.toggleMetroSelection(it) },
                    )
                    2 -> LeaguesStep(
                        leagues = state.availableLeagues,
                        enabledLeagues = state.enabledLeagues,
                        onToggleLeague = { viewModel.toggleLeagueSelection(it) },
                        onSelectAll = { viewModel.setEnabledLeagues(state.availableLeagues.map { it.key }.toSet()) },
                        onClearAll = { viewModel.setEnabledLeagues(emptySet()) },
                    )
                    3 -> TeamsStep(
                        continueFocus = primaryFocus.takeIf { state.isTvDevice },
                        state = state,
                        onToggleTeam = { key, enabled -> viewModel.toggleMyTeamEnabled(key, enabled) },
                    )
                    else -> PlaylistStep(
                        sources = state.sources,
                        isTvDevice = state.isTvDevice,
                        onAddXtream = { editorTarget = SourceEditorTarget(null, SourceType.XTREAM) },
                        onAddPortal = { editorTarget = SourceEditorTarget(null, SourceType.STALKER) },
                        onAddM3u = { editorTarget = SourceEditorTarget(null, SourceType.M3U_PLAYLIST) },
                        onAddHdHomeRun = { editorTarget = SourceEditorTarget(null, SourceType.HDHOMERUN) },
                        onStartQr = { viewModel.startLanOnboarding() },
                        onImportFromTv = { showTvCloneImport = true },
                    )
                }
            }

            // Footer Navigation
            val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            val backArrow = if (isRtl) "→" else "←"
            val forwardArrow = if (isRtl) "←" else "→"
            if (!editingShortWindow) Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (step > 0) {
                    PlexActionPill(stringResource(R.string.onboarding_back_with_arrow, backArrow), selected = false) { step -= 1 }
                } else {
                    Spacer(Modifier.width(8.dp))
                }

                LaunchedEffect(step, state.isTvDevice) {
                    if (state.isTvDevice) {
                        androidx.compose.runtime.withFrameNanos { }
                        runCatching { primaryFocus.requestFocus() }
                    }
                }
                val nextLabel = when (step) {
                    0 -> stringResource(R.string.onboarding_get_started_with_arrow, forwardArrow)
                    4 -> stringResource(R.string.onboarding_finish_setup)
                    else -> stringResource(R.string.onboarding_continue_with_arrow, forwardArrow)
                }
                PlexActionPill(
                    label = nextLabel,
                    selected = true,
                    accentTint = PlexGold,
                    focusRequester = primaryFocus,
                ) {
                    if (step < 4) {
                        step += 1
                    } else {
                        viewModel.finishOnboarding()
                    }
                }
            }
        }

        if (showPrivacy) PrivacyPolicyDialog { showPrivacy = false }
        editorTarget?.let { target ->
            SourceEditorDialog(
                target = target,
                secretStore = viewModel.secretStore,
                onDismiss = { editorTarget = null },
                onSave = viewModel::saveSourceAndSync,
                onDiscoverHdHomeRun = viewModel::discoverHdHomeRunTuners,
            )
        }

        if (showTvCloneImport) {
            TvCloneImportDialog(
                onDiscoverTvs = viewModel::discoverLanCloneTvs,
                onPullAndImport = viewModel::pullLanCloneAndImport,
                onDismiss = { showTvCloneImport = false },
            )
        }

        if (state.lanSetup.isActive) {
            LanSetupModal(
                lanSetup = state.lanSetup,
                onDismiss = { viewModel.stopLanOnboarding() },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WelcomeStep(
    appLanguageTag: String,
    onSelectLanguage: (String) -> Unit,
    privacyFocus: FocusRequester,
    onPrivacy: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val minViewportHeight = maxHeight
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier.fillMaxWidth().heightIn(min = minViewportHeight),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    Modifier.widthIn(max = 780.dp).fillMaxWidth()
                        .background(PlexCardSurface, RoundedCornerShape(18.dp))
                        .border(1.dp, PlexBorderSubtle, RoundedCornerShape(18.dp))
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Image(
                            painterResource(R.drawable.dialbird_mark),
                            contentDescription = null,
                            modifier = Modifier.size(38.dp),
                        )
                        Text(
                            stringResource(R.string.onboarding_welcome_heading),
                            color = PlexWhite,
                            fontSize = 21.sp,
                            lineHeight = 26.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f),
                        )
                        PlexActionPill(
                            stringResource(R.string.common_privacy_policy),
                            focusRequester = privacyFocus,
                            onClick = onPrivacy,
                        )
                    }
                    Text(
                        stringResource(R.string.onboarding_welcome_body_1),
                        color = PlexTextMuted,
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                    )
                    Text(
                        stringResource(R.string.onboarding_welcome_body_2),
                        color = PlexTextMuted,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            stringResource(R.string.common_language),
                            color = PlexWhite,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PlexActionPill(
                                label = stringResource(R.string.common_system_default),
                                selected = appLanguageTag.isEmpty(),
                                accentTint = PlexGold,
                                onClick = { onSelectLanguage(DialbirdLocales.SYSTEM_TAG) },
                            )
                            DialbirdLocales.SUPPORTED.forEach { localeOption ->
                                PlexActionPill(
                                    label = localeOption.endonym,
                                    selected = appLanguageTag == localeOption.tag,
                                    accentTint = PlexGold,
                                    onClick = { onSelectLanguage(localeOption.tag) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MarketsStep(
    continueFocus: FocusRequester?,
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
            q in it.displayName.lowercase() || it.displayName.contains(q, ignoreCase = true) ||
                it.region.contains(q, ignoreCase = true) || it.cities.any { c -> c.contains(q, ignoreCase = true) }
        }
    }

    LazyVerticalGrid(
        columns = if (continueFocus != null) GridCells.Fixed(1) else GridCells.Adaptive(minSize = 190.dp),
        contentPadding = PaddingValues(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.onboarding_markets_prompt),
                    color = PlexTextMuted,
                    fontSize = 13.sp,
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    regions.forEach { reg ->
                        PlexActionPill(DialbirdStringMappers.localizedRegionLabel(reg), selected = reg in selectedRegions) { onToggleRegion(reg) }
                    }
                }

                ClubhouseTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    label = { Text(stringResource(R.string.onboarding_markets_search_label), color = PlexTextMuted, fontSize = 12.sp) },
                    singleLine = true,
                    colors = editorFieldColors(),
                    modifier = Modifier.fillMaxWidth().widthIn(max = 520.dp),
                )
            }
        }
        if (filteredMetros.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            Text(stringResource(R.string.onboarding_markets_empty), color = PlexTextMuted, modifier = Modifier.padding(vertical = 12.dp))
        }
        items(filteredMetros, key = { it.key }) { metro ->
            val isSelected = metro.key in selectedMetros
            SelectableChoiceTile(
                title = metro.displayName,
                continueFocus = continueFocus,
                subtitle = DialbirdStringMappers.localizedRegionLabel(metro.region),
                selected = isSelected,
                accentColor = PlexGold,
                onClick = { onToggleMetro(metro.key) },
            )
        }
    }
}

@Composable
private fun LeaguesStep(
    leagues: List<LeagueMeta>,
    enabledLeagues: Set<String>,
    onToggleLeague: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClearAll: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = pluralStringResource(R.plurals.onboarding_leagues_prompt, enabledLeagues.size, enabledLeagues.size),
                color = PlexTextMuted,
                fontSize = 13.sp,
                modifier = Modifier.weight(1f),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PlexActionPill(stringResource(R.string.onboarding_leagues_select_all), selected = false, onClick = onSelectAll)
                PlexActionPill(stringResource(R.string.common_clear), selected = false, onClick = onClearAll)
            }
        }

        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 190.dp),
            contentPadding = PaddingValues(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f),
        ) {
            items(leagues, key = { it.key }) { lg ->
                SelectableChoiceTile(
                    title = DialbirdStringMappers.localizedLeagueLabel(lg.key, lg.label),
                    subtitle = lg.key.uppercase(),
                    selected = lg.key in enabledLeagues,
                    accentColor = PlexLiveGreen,
                    onClick = { onToggleLeague(lg.key) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TeamsStep(
    continueFocus: FocusRequester?,
    state: MainUiState,
    onToggleTeam: (String, Boolean) -> Unit,
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var filterLeague by remember { mutableStateOf<String?>(null) }

    val teamLeaguesByKey = remember(state.myTeamEntities) {
        val parser = Json { ignoreUnknownKeys = true }
        state.myTeamEntities.associate { entity ->
            val keys = runCatching {
                parser.decodeFromString<List<OnboardingLeagueSlugRef>>(entity.leaguesJson).map { it.league_key }.toSet()
            }.getOrDefault(emptySet())
            entity.teamKey to keys
        }
    }

    val filteredTeams = remember(state.myTeamEntities, searchQuery, filterLeague) {
        val q = searchQuery.trim()
        state.myTeamEntities.filter { team ->
            val leagueOk = filterLeague == null || filterLeague in teamLeaguesByKey[team.teamKey].orEmpty()
            val queryOk = q.isEmpty() ||
                team.displayName.contains(q, ignoreCase = true) ||
                team.shortName.contains(q, ignoreCase = true) ||
                team.badgeCode.contains(q, ignoreCase = true)
            leagueOk && queryOk
        }.sortedWith(compareBy({ !it.enabled }, { it.displayName }))
    }

    val enabledCount = remember(state.myTeamEntities) { state.myTeamEntities.count { it.enabled } }

    LazyVerticalGrid(
        columns = if (continueFocus != null) GridCells.Fixed(1) else GridCells.Adaptive(minSize = 210.dp),
        contentPadding = PaddingValues(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = pluralStringResource(R.plurals.onboarding_teams_prompt, enabledCount, enabledCount),
                    color = PlexTextMuted,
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
                        label = { Text(stringResource(R.string.onboarding_teams_search_label), color = PlexTextMuted, fontSize = 12.sp) },
                        singleLine = true,
                        colors = editorFieldColors(),
                        modifier = Modifier.weight(1f).widthIn(max = 460.dp),
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PlexActionPill(stringResource(R.string.onboarding_teams_all_count, state.myTeamEntities.size), selected = filterLeague == null) {
                        filterLeague = null
                    }
                    state.availableLeagues.map { it.key }.filter { league -> teamLeaguesByKey.values.any { league in it } }.forEach { key ->
                        val fallback = state.availableLeagues.firstOrNull { it.key == key }?.label ?: key.uppercase()
                        val lbl = DialbirdStringMappers.localizedLeagueLabel(key, fallback)
                        PlexActionPill(lbl, selected = filterLeague == key) { filterLeague = key }
                    }
                }
            }
        }
        if (filteredTeams.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            Text(stringResource(R.string.onboarding_teams_empty), color = PlexTextMuted, modifier = Modifier.padding(vertical = 12.dp))
        }
        items(filteredTeams, key = { it.teamKey }) { team ->
            val leagueLabels = buildList {
                for (key in teamLeaguesByKey[team.teamKey].orEmpty()) {
                    val fallback = state.availableLeagues.firstOrNull { it.key == key }?.label ?: continue
                    add(DialbirdStringMappers.localizedLeagueLabel(key, fallback))
                }
            }
            SelectableChoiceTile(
                title = team.displayName,
                continueFocus = continueFocus,
                subtitle = leagueLabels.joinToString(" · ").ifBlank { team.badgeCode },
                selected = team.enabled,
                accentColor = PlexGold,
                onClick = { onToggleTeam(team.teamKey, !team.enabled) },
            )
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun PlaylistStep(
    isTvDevice: Boolean,
    sources: List<PlaylistSourceEntity>,
    onAddXtream: () -> Unit,
    onAddM3u: () -> Unit,
    onAddPortal: () -> Unit,
    onAddHdHomeRun: () -> Unit,
    onStartQr: () -> Unit,
    onImportFromTv: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = stringResource(if (isTvDevice) R.string.onboarding_playlist_prompt_tv else R.string.onboarding_playlist_prompt_handheld),
            color = PlexTextMuted,
            fontSize = 13.sp,
        )

        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PlexActionPill(stringResource(R.string.onboarding_add_xtream), selected = true, accentTint = PlexGold, onClick = onAddXtream)
            PlexActionPill(stringResource(if (isTvDevice) R.string.onboarding_add_m3u_tv else R.string.onboarding_add_m3u_handheld), selected = true, accentTint = PlexLiveGreen, onClick = onAddM3u)
            PlexActionPill(stringResource(R.string.onboarding_add_stalker), onClick = onAddPortal)
            PlexActionPill(stringResource(R.string.onboarding_add_hdhomerun), onClick = onAddHdHomeRun)
            PlexActionPill(stringResource(R.string.onboarding_scan_qr), selected = false, onClick = onStartQr)
            PlexActionPill(stringResource(R.string.tv_clone_import_btn), selected = false, onClick = onImportFromTv)
        }

        if (sources.isNotEmpty()) {
            Text(stringResource(R.string.onboarding_configured_sources, sources.size), color = PlexWhite, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            sources.forEach { src ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(PlexCardSurface)
                        .border(1.dp, PlexBorderSubtle, RoundedCornerShape(10.dp))
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val typeLabel = stringResource(DialbirdStringMappers.sourceTypeLabelRes(SourceType.fromString(src.sourceType)))
                    Text(src.name, color = PlexWhite, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Text(
                        pluralStringResource(R.plurals.onboarding_source_channels, src.lastSyncChannelCount, typeLabel, src.lastSyncChannelCount),
                        color = PlexLiveGreen,
                        fontSize = 12.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun SelectableChoiceTile(
    title: String,
    subtitle: String,
    selected: Boolean,
    accentColor: Color,
    continueFocus: FocusRequester? = null,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    var okArmed by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.then(if (continueFocus != null) Modifier.focusProperties { end = continueFocus } else Modifier)
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(
                when {
                    focused -> PlexCardSurfaceFocused
                    selected -> PlexCardSurfaceFocused
                    else -> PlexCardSurface
                }
            )
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = when {
                    focused -> PlexWhite
                    selected -> accentColor
                    else -> PlexBorderSubtle
                },
                shape = RoundedCornerShape(10.dp),
            )
            .onFocusChanged {
                focused = it.isFocused
                if (!it.isFocused) okArmed = false
            }
            .onKeyEvent { ev ->
                val native = ev.nativeKeyEvent
                if (!isConfirmKey(native.keyCode)) return@onKeyEvent false
                when (native.action) {
                    KeyEvent.ACTION_DOWN -> {
                        if (native.repeatCount == 0) okArmed = true
                        true
                    }
                    KeyEvent.ACTION_UP -> {
                        if (okArmed) {
                            okArmed = false
                            onClick()
                        }
                        true
                    }
                    else -> false
                }
            }
            .toggleable(value = selected, role = Role.Checkbox, onValueChange = { onClick() })
            .heightIn(min = 52.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(12.dp)
                .clip(CircleShape)
                .background(if (selected) accentColor else PlexBorderSubtle),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = PlexWhite,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                color = PlexTextSubtle,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selected) {
            Text("✓", color = accentColor, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        }
    }
}
