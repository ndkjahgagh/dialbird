package com.dialbird.app.ui.sports

import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.ui.semantics.heading
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.LocalMinuteClockEpoch
import com.dialbird.app.ui.theme.DialbirdAccentText
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import com.dialbird.app.NavSection
import com.dialbird.app.i18n.shortLabelRes
import com.dialbird.app.ui.LocalIsVoiceSearchAvailable
import com.dialbird.app.ui.LocalLaunchVoiceSearch
import java.util.Locale
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.OnboardingStepKind
import com.dialbird.app.SportsSubTab
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.GameScorecardPolicy
import com.dialbird.app.sports.GameStatusCategory
import com.dialbird.app.sports.MyTeamCard
import com.dialbird.app.sports.MyTeamsSchedulePolicy
import com.dialbird.app.sports.PrimaryActionKind
import com.dialbird.app.sports.selectHealthyFeedIndex
import com.dialbird.app.ui.LocalVectorBadge
import com.dialbird.app.ui.parseHexColor
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdCardSurfaceFocused
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.confidenceColor
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.rememberEpgNowBucketSecState
import java.util.TimeZone

private val SportsSubTabShape = RoundedCornerShape(8.dp)
private val SportsIndicatorShape = RoundedCornerShape(1.5.dp)
private val SportsProgressShape = RoundedCornerShape(2.dp)
private val SportsLeagueBarShape = RoundedCornerShape(10.dp)
private val SportsSpotlightShape = RoundedCornerShape(12.dp)
private val SportsTeamDialogCardShape = RoundedCornerShape(10.dp)
private val SPORTS_CFB_FILTERS = listOf(
    "top25" to Res.string.sports_cfb_top25,
    "sec" to Res.string.sports_cfb_sec,
    "live" to Res.string.sports_cfb_live,
    "all" to Res.string.sports_cfb_all,
)
private val SPORTS_TABS_ALL = SportsSubTab.entries
private val SPORTS_TABS_NO_REPLAYS = SportsSubTab.entries.filter { it != SportsSubTab.REPLAYS }

@Stable
private class MyTeamsSpotlightState(
    initialTeamKey: String,
    initialGameId: String,
) {
    var focusedTeamKey by mutableStateOf(initialTeamKey)
    var focusedGameId by mutableStateOf(initialGameId)
}

@Composable
private fun primaryActionDisplayLabel(kind: PrimaryActionKind): String =
    stringResource(DialbirdStringMappers.primaryActionLabelRes(kind))

@Composable
fun SportsScreen(
    state: MainUiState,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    isPhoneCompact: Boolean = false,
) {
    val nowSecState = rememberEpgNowBucketSecState()
    val availableChannels = remember(state.visibleChannels, state.sources, state.effectiveParentRules) {
        val sources = state.sources.filter { it.enabled }.mapTo(hashSetOf()) { it.id }
        state.visibleChannels.filter { it.sourceId in sources && state.effectiveParentRules.allows(it) }.associateBy { it.channelId }
    }
    val providerEvents = remember(state.providerEvents, availableChannels) {
        state.providerEvents.mapNotNull { event ->
            val feeds = event.feeds.filter { it.channelId in availableChannels }
            if (feeds.isEmpty()) null else event.copy(feeds = feeds, primaryChannelId = feeds.first().channelId)
        }
    }
    val catchup by remember(providerEvents, state.myTeams, state.games, availableChannels, state.effectiveParentRules, nowSecState) {
        androidx.compose.runtime.derivedStateOf {
            if (state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays) {
                emptyList()
            } else {
                val now = nowSecState.value
                val seen = LinkedHashMap<Pair<String?, Long?>, GameEventItem>()
                fun consider(event: GameEventItem) {
                    if (!event.isCompleted) return
                    val channel = availableChannels[event.catchupChannelId] ?: return
                    val program = event.catchupProgram ?: return
                    if (!com.dialbird.app.data.config.StreamUrlResolver.isCatchupAvailable(channel, program, now)) return
                    seen.putIfAbsent(event.catchupChannelId to program.startEpochSec, event)
                }
                providerEvents.forEach(::consider)
                state.myTeams.forEach { team -> team.upcoming14d.forEach(::consider) }
                state.games.forEach(::consider)
                seen.values.toList()
            }
        }
    }
    val hasContinueWatchingReplays = remember(state.continueWatching, state.sportsReplays) {
        val availableReplayIds = state.sportsReplays.mapTo(HashSet()) { it.replayId }
        state.continueWatching.any {
            when (it.itemType.lowercase(Locale.ROOT)) {
                "replay", "vod" -> it.itemId in availableReplayIds
                "catchup" -> true
                else -> false
            }
        }
    }
    val hasReplays = catchup.isNotEmpty() || state.sportsReplays.isNotEmpty() || hasContinueWatchingReplays
    val activeTab = if (!hasReplays && state.activeSportsTab == SportsSubTab.REPLAYS) SportsSubTab.GAME_HUB else state.activeSportsTab
    LaunchedEffect(activeTab, state.activeSportsTab) {
        if (activeTab != state.activeSportsTab) viewModel.selectSportsSubTab(activeTab)
    }
    var showStandings by rememberSaveable { mutableStateOf(false) }
    val standingsLeagues = remember(state.availableLeagues, state.enabledLeagues) {
        val enabled = state.availableLeagues.filter { it.key in state.enabledLeagues }
        enabled.ifEmpty { state.availableLeagues }
    }
    var standingsLeagueKey by rememberSaveable {
        mutableStateOf(state.selectedLeague.takeIf { it != "all" }.orEmpty())
    }
    val effectiveStandingsLeagueKey = remember(standingsLeagueKey, standingsLeagues, state.selectedLeague) {
        when {
            standingsLeagueKey.isNotBlank() && standingsLeagues.any { it.key == standingsLeagueKey } -> standingsLeagueKey
            state.selectedLeague != "all" && standingsLeagues.any { it.key == state.selectedLeague } -> state.selectedLeague
            else -> standingsLeagues.firstOrNull()?.key ?: "nfl"
        }
    }
    var boxScoreGame by remember { mutableStateOf<GameEventItem?>(null) }
    val openBoxScore: (GameEventItem) -> Unit = { g ->
        val eventId = g.espnEventId.ifBlank { g.gameId }
        if (g.league.isNotBlank() && eventId.isNotBlank()) {
            boxScoreGame = g
            viewModel.loadGameBoxScore("", g.league, eventId)
        }
    }
    val visibleSubTabs = if (hasReplays) SPORTS_TABS_ALL else SPORTS_TABS_NO_REPLAYS
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f).horizontalScroll(rememberScrollState()).selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    visibleSubTabs.forEach { tab ->
                        androidx.compose.runtime.key(tab) {
                            SportsSubTabItem(
                                tab = tab,
                                active = !showStandings && tab == activeTab,
                                onSelect = {
                                    showStandings = false
                                    viewModel.selectSportsSubTab(tab)
                                },
                            )
                        }
                    }
                    SportsTopTabItem(
                        label = stringResource(Res.string.sports_standings_tab),
                        active = showStandings,
                        onSelect = { showStandings = true },
                    )
                }
                DialbirdActionPill(stringResource(Res.string.common_refresh)) {
                    if (showStandings && effectiveStandingsLeagueKey.isNotBlank()) {
                        viewModel.loadLeagueStandings("", effectiveStandingsLeagueKey, forceRefresh = true)
                    } else {
                        viewModel.refreshSportsData(force = true)
                    }
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
        }

        if (showStandings) {
            LeagueStandingsTab(
                state = state,
                standingsLeagues = standingsLeagues,
                selectedLeagueKey = effectiveStandingsLeagueKey,
                onSelectLeague = { standingsLeagueKey = it },
                viewModel = viewModel,
            )
        } else {
            when (activeTab) {
                SportsSubTab.MY_TEAMS -> MyTeamsTab(
                    state = state,
                    viewModel = viewModel,
                    activeTimeZone = activeTimeZone,
                    isPhoneCompact = isPhoneCompact,
                    onOpenBoxScore = openBoxScore,
                )
                SportsSubTab.GAME_HUB -> GameHubTab(
                    providerEvents = providerEvents,
                    state = state,
                    viewModel = viewModel,
                    activeTimeZone = activeTimeZone,
                    isPhoneCompact = isPhoneCompact,
                    onOpenBoxScore = openBoxScore,
                )
                SportsSubTab.REPLAYS -> GameReplaysTab(
                    catchup = catchup,
                    state = state,
                    viewModel = viewModel,
                )
            }
        }
    }

    boxScoreGame?.let { g ->
        BoxScoreDialog(
            game = g,
            sportsState = state.sports,
            onRefresh = {
                val eventId = g.espnEventId.ifBlank { g.gameId }
                if (g.league.isNotBlank() && eventId.isNotBlank()) {
                    viewModel.loadGameBoxScore("", g.league, eventId, forceRefresh = true)
                }
            },
            onDismiss = { boxScoreGame = null },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MyTeamsTab(
    state: MainUiState,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone,
    isPhoneCompact: Boolean,
    onOpenBoxScore: (GameEventItem) -> Unit = {},
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val tomorrowLabel = stringResource(Res.string.common_tomorrow)
    val noMatchingBroadcastToast = stringResource(Res.string.sports_no_matching_broadcast_toast)
    val feedOfflineToast = stringResource(Res.string.sports_feed_offline_toast)
    val replaysLocked = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays
    fun GameEventItem.sanitizedForParental(): GameEventItem =
        if (replaysLocked && isCompleted) copy(matchedReplay = null, catchupChannelId = null, catchupProgram = null) else this
    val nowSec = LocalMinuteClockEpoch.current / 1000L
    val focusRestore = rememberTvFocusRestoreScope()
    val fallbackFocus = remember { FocusRequester() }
    val schedule = remember(state.myTeams, nowSec / 60L, activeTimeZone, activeLocale, tomorrowLabel) {
        MyTeamsSchedulePolicy.buildSchedule(
            state.myTeams,
            nowSec,
            activeTimeZone.id,
            localeTag = activeLocale.toLanguageTag(),
            tomorrowLabel = tomorrowLabel,
        )
    }
    val allScheduledGames = remember(schedule) {
        schedule.gamesToday + schedule.next7Days.flatMap { it.games }
    }

    var lastTeamTarget by rememberSaveable { mutableStateOf<String?>(null) }
    val restoreTeamTarget = if (state.pendingContentFocusRestore) {
        lastTeamTarget?.takeIf { target ->
            state.myTeams.any { "team_${it.key}" == target } || allScheduledGames.any { it.game.gameId == target }
        } ?: state.lastReturnedTeamKey?.takeIf { key -> state.myTeams.any { it.key == key } }?.let { "team_$it" }
            ?: state.myTeams.firstOrNull()?.let { "team_${it.key}" }
    } else null
    val spotlightState = remember {
        MyTeamsSpotlightState(
            initialTeamKey = state.lastReturnedTeamKey ?: state.myTeams.firstOrNull()?.key.orEmpty(),
            initialGameId = state.lastReturnedGameId ?: allScheduledGames.firstOrNull()?.game?.gameId.orEmpty(),
        )
    }

    LaunchedEffect(state.myTeams, allScheduledGames) {
        if (spotlightState.focusedTeamKey.isBlank() || state.myTeams.none { it.key == spotlightState.focusedTeamKey }) {
            spotlightState.focusedTeamKey = state.lastReturnedTeamKey?.takeIf { tk -> state.myTeams.any { it.key == tk } }
                ?: schedule.gamesToday.firstOrNull()?.matchedTeams?.firstOrNull()?.key
                ?: state.myTeams.firstOrNull()?.key
                ?: ""
        }
        if (spotlightState.focusedGameId.isBlank() || allScheduledGames.none { it.game.gameId == spotlightState.focusedGameId }) {
            spotlightState.focusedGameId = allScheduledGames.firstOrNull()?.game?.gameId.orEmpty()
        }
    }

    var broadcastPickerGame by remember { mutableStateOf<GameEventItem?>(null) }
    var scheduleDialogTeam by remember { mutableStateOf<MyTeamCard?>(null) }

    // UI-P0-13: Restore TV focus when dismissing BroadcastPickerDialog or TeamScheduleDialog (0 D-pad recompositions).
    RestoreFocusOnOverlayDismiss(
        overlayOpen = broadcastPickerGame != null || scheduleDialogTeam != null,
        restoreTargetProvider = { focusRestore.lastFocused ?: fallbackFocus },
        enabled = state.isTvDevice,
    )

    if (state.myTeams.isEmpty()) {
        val noneEnabled = state.myTeamEntities.none { it.enabled }
        Box(restoredSportsFocus(state.pendingContentFocusRestore && (noneEnabled || state.hasLoadedScoresOnce), viewModel)) {
            DialbirdInfoCard(
                title = stringResource(if (!state.hasLoadedScoresOnce && !noneEnabled) Res.string.sports_loading_my_teams else Res.string.sports_your_teams),
                body = stringResource(if (noneEnabled) Res.string.sports_choose_teams_body else Res.string.sports_fetching_schedules_body),
                actionLabel = stringResource(Res.string.sports_choose_teams),
                onAction = { viewModel.openOnboardingWizard(OnboardingStepKind.TEAMS) },
            )
        }
        return
    }

    val outerState = rememberLazyListState()
    val restoreGroupIndex = when {
        restoreTeamTarget == null -> -1
        restoreTeamTarget.startsWith("team_") -> 2 + schedule.next7Days.size
        schedule.gamesToday.any { it.game.gameId == restoreTeamTarget } -> 1
        else -> schedule.next7Days.indexOfFirst { d -> d.games.any { it.game.gameId == restoreTeamTarget } }
            .let { if (it >= 0) it + 2 else -1 }
    }
    LaunchedEffect(restoreTeamTarget, restoreGroupIndex) {
        if (restoreGroupIndex >= 0) outerState.scrollToItem(restoreGroupIndex)
    }
    val myTeamsBody: @Composable () -> Unit = {
    LazyColumn(
        state = outerState,
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        contentPadding = PaddingValues(bottom = 28.dp),
    ) {
        item(key = "spotlight", contentType = "sports_spotlight") {
            MyTeamsSpotlightBanner(
                spotlightState = spotlightState,
                myTeams = state.myTeams,
                allScheduledGames = allScheduledGames,
                nowSec = nowSec,
                unhealthyIds = state.unhealthyChannelIds,
                reminders = state.reminders,
                activeTimeZone = activeTimeZone,
                use24Hour = state.use24HourTime,
                isPhoneCompact = isPhoneCompact,
                replaysLocked = replaysLocked,
                onOpenGame = { g, idx, originKey ->
                    lastTeamTarget = g.gameId
                    viewModel.openGameInSinglePlayer(g, idx, originTeamKey = originKey)
                },
                onOpenReplay = { g, originKey ->
                    lastTeamTarget = g.gameId
                    viewModel.openGameReplayIfAvailable(g, originTeamKey = originKey)
                },
                onChooseBroadcast = { g ->
                    lastTeamTarget = g.gameId
                    broadcastPickerGame = g
                },
                onOpenBoxScore = onOpenBoxScore,
                onToggleReminder = { g, chId, rem ->
                    if (rem != null) {
                        viewModel.cancelReminder(rem.reminderId)
                    } else {
                        viewModel.scheduleReminder(
                            title = g.title.ifBlank { g.shortTitle },
                            subtitle = g.broadcastNetworks.firstOrNull().orEmpty(),
                            channelId = chId,
                            gameId = g.gameId,
                            triggerEpochSec = g.startTs,
                        )
                    }
                },
            )
        }

        item(key = "games_today", contentType = "sports_day_section") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(Res.string.sports_games_today),
                        color = DialbirdWhite,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (schedule.gamesToday.isNotEmpty()) {
                        val liveCount = remember(schedule.gamesToday) { schedule.gamesToday.count { it.game.isLive } }
                        DialbirdMetadataTag(
                            text = if (liveCount > 0) {
                                stringResource(Res.string.sports_today_live_count, liveCount, schedule.gamesToday.size)
                            } else {
                                stringResource(Res.string.sports_today_count, schedule.gamesToday.size)
                            },
                            tint = if (liveCount > 0) DialbirdLiveGreen else DialbirdAccentText,
                        )
                    }
                }
                if (schedule.gamesToday.isEmpty()) {
                    Text(
                        text = stringResource(if (!state.hasLoadedScoresOnce) Res.string.sports_loading_todays_games else Res.string.sports_no_games_today),
                        color = DialbirdTextMuted,
                        fontSize = 13.sp,
                    )
                } else {
                    val rowState = rememberLazyListState()
                    LaunchedEffect(restoreTeamTarget, schedule.gamesToday) {
                        val index = schedule.gamesToday.indexOfFirst { it.game.gameId == restoreTeamTarget }
                        if (index >= 0) rowState.scrollToItem(index)
                    }
                    LazyRow(state = rowState, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(schedule.gamesToday, key = { "today_${it.game.gameId}" }, contentType = { "sports_scorecard" }) { item ->
                            val sanitizedGame = remember(item.game, replaysLocked) { item.game.sanitizedForParental() }
                            val cardFocus = remember(sanitizedGame.gameId) { FocusRequester() }
                            val matchedNames = remember(item.matchedTeams) { item.matchedTeams.map { it.shortName } }
                            GameScorecard(
                                game = sanitizedGame,
                                unhealthyIds = state.unhealthyChannelIds,
                                includeDateForScheduled = false,
                                sportDisambiguationLabel = item.sportDisambiguationLabel,
                                matchedTeamNames = matchedNames,
                                activeTimeZone = activeTimeZone,
                                use24Hour = state.use24HourTime,
                                modifier = Modifier.width(if (isPhoneCompact) 280.dp else 320.dp)
                                    .focusRequester(cardFocus)
                                    .then(restoredSportsFocus(restoreTeamTarget == sanitizedGame.gameId, viewModel)),
                                onFocused = {
                                    focusRestore.record(cardFocus)
                                    spotlightState.focusedGameId = sanitizedGame.gameId
                                    item.matchedTeams.firstOrNull()?.let { spotlightState.focusedTeamKey = it.key }
                                },
                                onLongClick = {
                                    focusRestore.record(cardFocus)
                                    val g = sanitizedGame
                                    lastTeamTarget = g.gameId
                                    when {
                                        g.hasTvMultiViewAction(state) || g.feeds.size > 1 -> broadcastPickerGame = g
                                        !g.isLive && !g.isCompleted && g.startTs > nowSec -> {
                                            val rem = state.reminders.firstOrNull { it.gameId == g.gameId }
                                            if (rem != null) {
                                                viewModel.cancelReminder(rem.reminderId)
                                            } else {
                                                val topId = g.feeds.getOrNull(selectHealthyFeedIndex(g.feeds, state.unhealthyChannelIds))?.channelId.orEmpty()
                                                viewModel.scheduleReminder(
                                                    title = g.title.ifBlank { g.shortTitle },
                                                    subtitle = g.broadcastNetworks.firstOrNull().orEmpty(),
                                                    channelId = topId,
                                                    gameId = g.gameId,
                                                    triggerEpochSec = g.startTs,
                                                )
                                            }
                                        }
                                        g.isCompleted && !replaysLocked -> viewModel.openGameReplayIfAvailable(g, item.matchedTeams.firstOrNull()?.key)
                                    }
                                },
                                onClick = {
                                    focusRestore.record(cardFocus)
                                    val g = sanitizedGame
                                    lastTeamTarget = g.gameId
                                    val bestIdx = selectHealthyFeedIndex(g.feeds, state.unhealthyChannelIds)
                                    val topFeed = g.feeds.getOrNull(bestIdx)
                                    val allOffline = g.feeds.isNotEmpty() && g.feeds.all { it.channelId in state.unhealthyChannelIds }
                                    val actionKind = GameScorecardPolicy.resolvePrimaryActionKind(g, topFeed, allOffline)
                                    // UI-P1-18: Unify card click behavior with Event Guide (open BroadcastPickerDialog when feeds.size > 1).
                                    when {
                                        actionKind == PrimaryActionKind.WATCH_REPLAY && !replaysLocked -> viewModel.openGameReplayIfAvailable(g, item.matchedTeams.firstOrNull()?.key)
                                        g.feeds.size > 1 -> broadcastPickerGame = g
                                        actionKind != PrimaryActionKind.NONE && g.feeds.isNotEmpty() -> viewModel.openGameInSinglePlayer(g, bestIdx, item.matchedTeams.firstOrNull()?.key)
                                        else -> viewModel.showToast(noMatchingBroadcastToast)
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }

        items(schedule.next7Days, key = { "day_${it.dayKey}" }, contentType = { "sports_day_section" }) { dayGroup ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    dayGroup.dayHeader,
                    color = DialbirdWhite,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
                val rowState = rememberLazyListState()
                LaunchedEffect(restoreTeamTarget, dayGroup.games) {
                    val index = dayGroup.games.indexOfFirst { it.game.gameId == restoreTeamTarget }
                    if (index >= 0) rowState.scrollToItem(index)
                }
                LazyRow(state = rowState, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(dayGroup.games, key = { "${dayGroup.dayKey}_${it.game.gameId}" }, contentType = { "sports_scorecard" }) { item ->
                        val sanitizedGame = remember(item.game, replaysLocked) { item.game.sanitizedForParental() }
                        val cardFocus = remember("${dayGroup.dayKey}_${sanitizedGame.gameId}") { FocusRequester() }
                        val matchedNames = remember(item.matchedTeams) { item.matchedTeams.map { it.shortName } }
                        val topStatusLabel = DialbirdStringMappers.localizedGameTopStatus(
                            sanitizedGame,
                            includeDateForScheduled = true,
                            timeZone = activeTimeZone,
                            use24Hour = state.use24HourTime,
                            locale = activeLocale,
                        )
                        val scheduledToast = stringResource(Res.string.sports_scheduled_toast, topStatusLabel)
                        GameScorecard(
                            game = sanitizedGame,
                            unhealthyIds = state.unhealthyChannelIds,
                            includeDateForScheduled = false,
                            sportDisambiguationLabel = item.sportDisambiguationLabel,
                            matchedTeamNames = matchedNames,
                            activeTimeZone = activeTimeZone,
                            use24Hour = state.use24HourTime,
                            modifier = Modifier.width(if (isPhoneCompact) 280.dp else 320.dp)
                                .focusRequester(cardFocus)
                                .then(restoredSportsFocus(restoreTeamTarget == sanitizedGame.gameId, viewModel)),
                            onFocused = {
                                focusRestore.record(cardFocus)
                                spotlightState.focusedGameId = sanitizedGame.gameId
                                item.matchedTeams.firstOrNull()?.let { spotlightState.focusedTeamKey = it.key }
                            },
                            onLongClick = {
                                focusRestore.record(cardFocus)
                                val g = sanitizedGame
                                lastTeamTarget = g.gameId
                                when {
                                    g.hasTvMultiViewAction(state) || g.feeds.size > 1 -> broadcastPickerGame = g
                                    !g.isLive && !g.isCompleted && g.startTs > nowSec -> {
                                        val rem = state.reminders.firstOrNull { it.gameId == g.gameId }
                                        if (rem != null) {
                                            viewModel.cancelReminder(rem.reminderId)
                                        } else {
                                            val topId = g.feeds.getOrNull(selectHealthyFeedIndex(g.feeds, state.unhealthyChannelIds))?.channelId.orEmpty()
                                            viewModel.scheduleReminder(
                                                title = g.title.ifBlank { g.shortTitle },
                                                subtitle = g.broadcastNetworks.firstOrNull().orEmpty(),
                                                channelId = topId,
                                                gameId = g.gameId,
                                                triggerEpochSec = g.startTs,
                                            )
                                        }
                                    }
                                }
                            },
                            onClick = {
                                focusRestore.record(cardFocus)
                                val g = sanitizedGame
                                lastTeamTarget = g.gameId
                                val bestIdx = selectHealthyFeedIndex(g.feeds, state.unhealthyChannelIds)
                                when {
                                    g.feeds.size > 1 -> broadcastPickerGame = g
                                    g.feeds.isNotEmpty() -> viewModel.openGameInSinglePlayer(g, bestIdx, item.matchedTeams.firstOrNull()?.key)
                                    else -> viewModel.showToast(scheduledToast)
                                }
                            },
                        )
                    }
                }
            }
        }

        item(key = "all_teams_row", contentType = "sports_teams_section") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(Res.string.sports_all_my_teams),
                    color = DialbirdWhite,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
                val rowState = rememberLazyListState()
                LaunchedEffect(restoreTeamTarget, state.myTeams) {
                    val index = state.myTeams.indexOfFirst { "team_${it.key}" == restoreTeamTarget }
                    if (index >= 0) rowState.scrollToItem(index)
                }
                LazyRow(state = rowState, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    itemsIndexed(state.myTeams, key = { _, it -> "team_${it.key}" }, contentType = { _, _ -> "sports_team_card" }) { idx, team ->
                        val teamFocus = remember(team.key) { FocusRequester() }
                        val nextOrLive = team.liveGame ?: team.nextGame
                        DialbirdDoubleRingCard(
                            modifier = Modifier.width(210.dp)
                                .focusRequester(if (idx == 0) fallbackFocus else teamFocus)
                                .then(restoredSportsFocus(restoreTeamTarget == "team_${team.key}", viewModel)),
                            onFocused = {
                                focusRestore.record(if (idx == 0) fallbackFocus else teamFocus)
                                spotlightState.focusedTeamKey = team.key
                            },
                            onClick = {
                                focusRestore.record(if (idx == 0) fallbackFocus else teamFocus)
                                lastTeamTarget = "team_${team.key}"
                                scheduleDialogTeam = team
                            },
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    LocalVectorBadge(team.badgeCode, team.primaryColor, team.accentColor, 38.dp)
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(team.displayName, color = DialbirdWhite, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            text = if (team.liveGame != null) {
                                                stringResource(Res.string.sports_live_now)
                                            } else {
                                                pluralStringResource(Res.plurals.sports_upcoming_count, team.upcoming14d.size, team.upcoming14d.size)
                                            },
                                            color = if (team.liveGame != null) DialbirdLiveGreen else DialbirdTextMuted,
                                            fontSize = 11.sp,
                                        )
                                    }
                                }
                                if (nextOrLive != null) {
                                    val nextStatus = DialbirdStringMappers.localizedGameTopStatus(
                                        nextOrLive,
                                        includeDateForScheduled = true,
                                        timeZone = activeTimeZone,
                                        use24Hour = state.use24HourTime,
                                        locale = activeLocale,
                                    )
                                    Text(
                                        text = "${nextOrLive.shortTitle} · $nextStatus",
                                        color = DialbirdTextMuted,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    }
    if (!state.isTvDevice) {
        PullToRefreshBox(
            isRefreshing = state.isSyncing,
            onRefresh = { viewModel.refreshSportsData(force = true) },
            modifier = Modifier.fillMaxSize(),
        ) { myTeamsBody() }
    } else {
        myTeamsBody()
    }

    broadcastPickerGame?.let { g ->
        val recIdx = selectHealthyFeedIndex(g.feeds, state.unhealthyChannelIds)
        BroadcastPickerDialog(
            title = g.title.ifBlank { g.shortTitle },
            feeds = g.feeds,
            recommendedIndex = recIdx,
            activeIndex = recIdx,
            isInPlayer = false,
            unhealthyIds = state.unhealthyChannelIds,
            onSelectFeed = { idx ->
                broadcastPickerGame = null
                val originKey = spotlightState.focusedTeamKey.ifBlank { state.myTeams.firstOrNull()?.key }
                viewModel.openGameInSinglePlayer(g, idx, originTeamKey = originKey)
            },
            onOfflineSelected = { viewModel.showToast(feedOfflineToast) },
            onAddToMultiView = if (g.hasTvMultiViewAction(state)) ({
                broadcastPickerGame = null
                viewModel.addGameToMultiView(g, recIdx)
            }) else null,
            onOpenBoxScore = if ((g.isLive || g.isCompleted) && g.league.isNotBlank() && (g.espnEventId.isNotBlank() || g.gameId.isNotBlank())) ({
                broadcastPickerGame = null
                onOpenBoxScore(g)
            }) else null,
            onDismiss = { broadcastPickerGame = null },
        )
    }

    scheduleDialogTeam?.let { team ->
        TeamScheduleDialog(
            team = team,
            unhealthyIds = state.unhealthyChannelIds,
            reminders = state.reminders,
            activeTimeZone = activeTimeZone,
            use24Hour = state.use24HourTime,
            replaysLocked = replaysLocked,
            onSelectGame = { g, idx ->
                scheduleDialogTeam = null
                viewModel.openGameInSinglePlayer(g, idx, originTeamKey = team.key)
            },
            onOpenReplay = { g ->
                scheduleDialogTeam = null
                viewModel.openGameReplayIfAvailable(g, originTeamKey = team.key)
            },
            onChooseBroadcast = { g ->
                scheduleDialogTeam = null
                broadcastPickerGame = g
            },
            onToggleReminder = { g, chId, rem ->
                if (rem != null) {
                    viewModel.cancelReminder(rem.reminderId)
                } else {
                    viewModel.scheduleReminder(
                        title = g.title.ifBlank { g.shortTitle },
                        subtitle = g.broadcastNetworks.firstOrNull().orEmpty(),
                        channelId = chId,
                        gameId = g.gameId,
                        triggerEpochSec = g.startTs,
                    )
                }
            },
            onDismiss = { scheduleDialogTeam = null },
        )
    }
}

@Composable
private fun MyTeamsSpotlightBanner(
    spotlightState: MyTeamsSpotlightState,
    myTeams: List<MyTeamCard>,
    allScheduledGames: List<com.dialbird.app.sports.ScheduledMyTeamGame>,
    nowSec: Long,
    unhealthyIds: Set<String>,
    reminders: List<ReminderEntity>,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    isPhoneCompact: Boolean,
    replaysLocked: Boolean = false,
    onOpenGame: (GameEventItem, Int, String?) -> Unit,
    onOpenReplay: (GameEventItem, String?) -> Unit,
    onChooseBroadcast: (GameEventItem) -> Unit,
    onOpenBoxScore: (GameEventItem) -> Unit = {},
    onToggleReminder: (GameEventItem, String, ReminderEntity?) -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val palette = LocalDialbirdColors.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val focusedTeamKey = spotlightState.focusedTeamKey
    val focusedGameId = spotlightState.focusedGameId
    val activeTeam = remember(myTeams, focusedTeamKey) {
        myTeams.firstOrNull { it.key == focusedTeamKey } ?: myTeams.firstOrNull()
    }
    val focusedGame = remember(allScheduledGames, focusedGameId, activeTeam, nowSec / 60L, replaysLocked) {
        val raw = allScheduledGames.firstOrNull { it.game.gameId == focusedGameId }?.game
            ?: activeTeam?.let { MyTeamsSchedulePolicy.collectTeamUpcomingGames(it, nowSec).firstOrNull() }
        if (raw != null && replaysLocked && raw.isCompleted) {
            raw.copy(matchedReplay = null, catchupChannelId = null, catchupProgram = null)
        } else {
            raw
        }
    }
    val defaultAccent = DialbirdGold
    val primaryColor = remember(activeTeam?.primaryColor) { parseHexColor(activeTeam?.primaryColor) ?: Color(0xFF1F2937) }
    val accentColor = remember(activeTeam?.accentColor, defaultAccent) { parseHexColor(activeTeam?.accentColor) ?: defaultAccent }
    val bestIdx = remember(focusedGame, unhealthyIds) { focusedGame?.let { selectHealthyFeedIndex(it.feeds, unhealthyIds) } ?: 0 }
    val topFeed = focusedGame?.feeds?.getOrNull(bestIdx)
    val allOffline = focusedGame != null && focusedGame.feeds.isNotEmpty() && focusedGame.feeds.all { it.channelId in unhealthyIds }
    val actionKind = focusedGame?.let { GameScorecardPolicy.resolvePrimaryActionKind(it, topFeed, allOffline) } ?: PrimaryActionKind.NONE
    val statusCategory = focusedGame?.let(GameScorecardPolicy::classifyGameStatus)
    val cardBg = DialbirdCardSurface
    val bannerBrush = remember(primaryColor, cardBg, isRtl) {
        val stops = if (isRtl) {
            listOf(cardBg, primaryColor.copy(alpha = 0.16f))
        } else {
            listOf(primaryColor.copy(alpha = 0.16f), cardBg)
        }
        Brush.horizontalGradient(colors = stops)
    }
    val borderColor = if (palette.isDark) accentColor.copy(alpha = 0.48f) else DialbirdBorderSubtle

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(SportsSpotlightShape)
            .background(bannerBrush)
            .border(1.dp, borderColor, SportsSpotlightShape)
            .padding(if (isPhoneCompact) 14.dp else 18.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (activeTeam != null) {
                    LocalVectorBadge(activeTeam.badgeCode, activeTeam.primaryColor, activeTeam.accentColor, 42.dp)
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    if (focusedGame != null) {
                        val stat = DialbirdStringMappers.localizedGameTopStatus(focusedGame, true, activeTimeZone, use24Hour, activeLocale)
                        val awayScore = GameScorecardPolicy.formatTeamScore(focusedGame, isHome = false)
                        val homeScore = GameScorecardPolicy.formatTeamScore(focusedGame, isHome = true)
                        val showScorePill = (focusedGame.isLive || focusedGame.isCompleted) && awayScore.isNotBlank() && homeScore.isNotBlank()
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            DialbirdMetadataTag(
                                text = stat,
                                tint = when (statusCategory) {
                                    GameStatusCategory.LIVE -> DialbirdLiveGreen
                                    GameStatusCategory.POSTPONED, GameStatusCategory.CANCELED -> DialbirdRose
                                    else -> DialbirdAccentText
                                },
                            )
                            if (showScorePill) {
                                val awayCode = focusedGame.awayTeam.abbreviation
                                    .ifBlank { focusedGame.awayTeam.shortName.ifBlank { focusedGame.awayTeam.name }.take(4) }
                                    .uppercase(Locale.ROOT)
                                val homeCode = focusedGame.homeTeam.abbreviation
                                    .ifBlank { focusedGame.homeTeam.shortName.ifBlank { focusedGame.homeTeam.name }.take(4) }
                                    .uppercase(Locale.ROOT)
                                Text(
                                    text = "$awayCode $awayScore – $homeScore $homeCode".trim(),
                                    color = if (focusedGame.isLive) DialbirdLiveGreen else DialbirdWhite,
                                    style = TabularTextStyle,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    Text(
                        text = focusedGame?.title ?: activeTeam?.displayName ?: stringResource(Res.string.nav_sports_my_teams),
                        color = DialbirdWhite,
                        fontSize = if (isPhoneCompact) 16.sp else 19.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (focusedGame != null) {
                        val net = GameScorecardPolicy.formatPrimaryNetwork(focusedGame, topFeed)
                        val feedName = topFeed?.title?.takeIf { it.isNotBlank() && !it.equals(net, ignoreCase = true) }
                        val sub = listOfNotNull(net.takeIf { it.isNotBlank() }, feedName).joinToString(" · ")
                        if (sub.isNotBlank()) {
                            Text(
                                text = sub,
                                color = DialbirdTextMuted,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            if (focusedGame != null) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    when (actionKind) {
                        PrimaryActionKind.WATCH_REPLAY -> if (!replaysLocked) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.sports_action_watch_replay_title),
                                selected = true,
                                accentTint = DialbirdGold,
                                onClick = { onOpenReplay(focusedGame, activeTeam?.key) },
                            )
                        }
                        PrimaryActionKind.WATCH_LIVE,
                        PrimaryActionKind.TUNE_PREGAME,
                        PrimaryActionKind.VIEW_BROADCASTS -> {
                            if (focusedGame.feeds.isNotEmpty() && !allOffline) {
                                DialbirdActionPill(
                                    label = primaryActionDisplayLabel(actionKind),
                                    selected = true,
                                    accentTint = if (actionKind == PrimaryActionKind.WATCH_LIVE) DialbirdLiveGreen else DialbirdGold,
                                    onClick = { onOpenGame(focusedGame, bestIdx, activeTeam?.key) },
                                )
                            }
                        }
                        else -> Unit
                    }
                    if (focusedGame.feeds.size > 1) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.sports_action_broadcasts_count, focusedGame.feeds.size),
                            onClick = { onChooseBroadcast(focusedGame) },
                        )
                    }
                    if ((focusedGame.isLive || focusedGame.isCompleted) &&
                        focusedGame.league.isNotBlank() &&
                        (focusedGame.espnEventId.isNotBlank() || focusedGame.gameId.isNotBlank())
                    ) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.sports_box_score_button),
                            accentTint = DialbirdAccentText,
                            onClick = { onOpenBoxScore(focusedGame) },
                        )
                    }
                    SpotlightReminderPill(
                        focusedGame = focusedGame,
                        topFeed = topFeed,
                        reminders = reminders,
                        onToggleReminder = onToggleReminder,
                    )
                }
            }
        }
    }
}

@Composable
private fun SpotlightReminderPill(
    focusedGame: GameEventItem,
    topFeed: GameFeedOption?,
    reminders: List<ReminderEntity>,
    onToggleReminder: (GameEventItem, String, ReminderEntity?) -> Unit,
) {
    if (focusedGame.isLive || focusedGame.isCompleted) return
    val nowSec = LocalMinuteClockEpoch.current / 1000L
    if (focusedGame.startTs <= nowSec) return
    val existingRem = reminders.firstOrNull { it.gameId == focusedGame.gameId }
    val chId = topFeed?.channelId.orEmpty()
    DialbirdActionPill(
        label = stringResource(if (existingRem != null) Res.string.sports_reminder_set_check else Res.string.guide_set_reminder),
        selected = existingRem != null,
        accentTint = DialbirdGold,
        onClick = { onToggleReminder(focusedGame, chId, existingRem) },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GameHubTab(
    providerEvents: List<GameEventItem>,
    state: MainUiState,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone,
    isPhoneCompact: Boolean,
    onOpenBoxScore: (GameEventItem) -> Unit = {},
) {
    var broadcastPickerGame by remember { mutableStateOf<GameEventItem?>(null) }
    val focusRestore = rememberTvFocusRestoreScope()
    val allEventsFocus = remember { FocusRequester() }
    RestoreFocusOnOverlayDismiss(
        overlayOpen = broadcastPickerGame != null,
        restoreTargetProvider = { focusRestore.lastFocused ?: allEventsFocus },
        enabled = state.isTvDevice,
    )
    val gridState = rememberLazyGridState()
    val restoreGame = state.lastReturnedGameId.takeIf { state.pendingContentFocusRestore }
    val leagueRowState = rememberLazyListState()
    val replaysLocked = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays
    val events = remember(state.games, state.selectedLeague, providerEvents, replaysLocked) {
        val base = if (state.selectedLeague != "all") state.games else {
            val namedFeeds = state.games.flatMap { game -> game.feeds.filter { it.carriageConfidence == "live_event" }.map { it.channelId } }.toSet()
            val listings = providerEvents.filter { !it.isCompleted && (it.startTs > 0 || it.feeds.none { f -> f.channelId in namedFeeds }) }
            (listings + state.games).sortedWith(compareBy<GameEventItem> { !it.isLive }.thenBy { it.isCompleted }
                .thenBy { if (it.startTs == 0L) Long.MAX_VALUE else it.startTs })
        }
        if (replaysLocked) {
            base.map { g -> if (g.isCompleted) g.copy(matchedReplay = null, catchupChannelId = null, catchupProgram = null) else g }
        } else {
            base
        }
    }
    val restoreLeague = state.pendingContentFocusRestore &&
        (state.hasLoadedScoresOnce || state.enabledLeagues.isEmpty()) &&
        (state.enabledLeagues.isEmpty() || events.none { it.gameId == restoreGame })
    LaunchedEffect(restoreLeague) { if (restoreLeague) leagueRowState.scrollToItem(0) }
    LaunchedEffect(restoreGame, events) {
        if (restoreGame != null) {
            val index = events.indexOfFirst { it.gameId == restoreGame }
            if (index >= 0) gridState.scrollToItem(index)
        }
    }
    val visibleLeagues = remember(state.availableLeagues, state.enabledLeagues) {
        state.availableLeagues.filter { it.key in state.enabledLeagues }
    }

    val noChannelMatchedToast = stringResource(Res.string.sports_no_channel_matched_toast)
    val feedOfflineToast = stringResource(Res.string.sports_feed_offline_toast)
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        LazyRow(
            state = leagueRowState,
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup()
                .clip(SportsLeagueBarShape)
                .background(DialbirdDrawerBlack)
                .border(1.dp, DialbirdCardDivider, SportsLeagueBarShape),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            item(key = "lg_all", contentType = "league_chip") {
                DialbirdActionPill(
                    label = stringResource(Res.string.sports_all_events),
                    modifier = restoredSportsFocus(restoreLeague, viewModel),
                    focusRequester = allEventsFocus,
                    selected = state.selectedLeague == "all",
                    selectable = true,
                    maxLines = 1,
                    onClick = { viewModel.selectLeague("all") },
                )
            }
            if (visibleLeagues.isNotEmpty()) {
                item(key = "lg_sep", contentType = "league_sep") {
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .height(24.dp)
                            .background(DialbirdCardDivider),
                    )
                }
            }
            items(visibleLeagues, key = { it.key }, contentType = { "league_chip" }) { lg ->
                DialbirdActionPill(
                    label = DialbirdStringMappers.localizedLeagueLabel(lg.key, lg.label),
                    selected = state.selectedLeague == lg.key,
                    selectable = true,
                    accentTint = DialbirdGold,
                    maxLines = 1,
                    onClick = { viewModel.selectLeague(lg.key) },
                )
            }
        }

        if (visibleLeagues.isNotEmpty() && state.selectedLeague == "cfb") {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()).selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SPORTS_CFB_FILTERS.forEach { (k, labelRes) ->
                    DialbirdActionPill(
                        label = stringResource(labelRes),
                        selected = state.selectedSubfilter == k,
                        selectable = true,
                        accentTint = DialbirdGold,
                        maxLines = 1,
                        onClick = { viewModel.selectSubfilter(k) },
                    )
                }
            }
        }

        val activeLocale = rememberActiveDialbirdLocale()
        val lastUpdate = remember(state.lastScoresRefreshEpochSec, activeTimeZone, state.use24HourTime, activeLocale) {
            state.lastScoresRefreshEpochSec.takeIf { it > 0 }?.let { epoch ->
                LocaleFormatters.formatDateTimeWithZone(
                    epochMillis = (epoch * 1000.0).toLong(),
                    zoneId = activeTimeZone.toZoneId(),
                    use24Hour = state.use24HourTime,
                    locale = activeLocale,
                )
            }
        }
        val lastUpdateSentence = lastUpdate?.let { stringResource(Res.string.sports_scores_last_update, it) }
        if (visibleLeagues.isNotEmpty() && state.scoresStale && state.games.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    listOfNotNull(stringResource(Res.string.sports_scores_stale_notice), lastUpdateSentence).joinToString(" "),
                    color = com.dialbird.app.ui.theme.DialbirdAccentText, fontSize = 13.sp, modifier = Modifier.weight(1f),
                )
                DialbirdActionPill(stringResource(Res.string.common_retry)) { viewModel.refreshSportsData(force = true) }
            }
        }
        if (visibleLeagues.isEmpty() && events.isEmpty()) {
            DialbirdInfoCard(
                title = stringResource(Res.string.sports_no_events_title),
                body = stringResource(Res.string.sports_no_events_body),
                actionLabel = stringResource(Res.string.sports_choose_leagues),
                onAction = { viewModel.openOnboardingWizard(OnboardingStepKind.LEAGUES) },
            )
        } else if (events.isEmpty()) {
            if (!state.hasLoadedScoresOnce && !state.scoresStale) {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = if (isPhoneCompact) 300.dp else 260.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(6, key = { "shimmer_$it" }, contentType = { "shimmer" }) {
                        com.dialbird.app.ui.theme.DialbirdShimmerBox(Modifier.fillMaxWidth().height(128.dp), cornerRadius = 10.dp)
                    }
                }
            } else DialbirdInfoCard(
                title = stringResource(
                    when {
                        state.scoresStale -> Res.string.sports_scores_unavailable_title
                        !state.hasLoadedScoresOnce -> Res.string.sports_loading_events_title
                        else -> Res.string.sports_no_events_filter_title
                    }
                ),
                body = if (state.scoresStale) {
                    listOfNotNull(stringResource(Res.string.sports_espn_refresh_failed), lastUpdateSentence).joinToString(" ")
                } else stringResource(Res.string.sports_switch_leagues_hint),
                actionLabel = stringResource(Res.string.sports_refresh_events),
                onAction = { viewModel.refreshSportsData(force = true) },
            )
        } else {
            val gridBody: @Composable () -> Unit = {
                LazyVerticalGrid(
                    state = gridState,
                    modifier = Modifier.fillMaxSize(),
                    columns = GridCells.Adaptive(minSize = if (isPhoneCompact) 300.dp else 260.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(bottom = 28.dp),
                ) {
                    itemsIndexed(events, key = { _, g -> g.gameId }, contentType = { _, _ -> "sports_scorecard" }) { _, g ->
                        val cardFocus = remember(g.gameId) { FocusRequester() }
                        val canShowBoxScore = (g.isLive || g.isCompleted) &&
                            g.league.isNotBlank() &&
                            (g.espnEventId.isNotBlank() || g.gameId.isNotBlank())
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            GameScorecard(
                                modifier = Modifier
                                    .focusRequester(cardFocus)
                                    .then(restoredSportsFocus(restoreGame == g.gameId, viewModel)),
                                game = g,
                                unhealthyIds = state.unhealthyChannelIds,
                                includeDateForScheduled = true,
                                activeTimeZone = activeTimeZone,
                                use24Hour = state.use24HourTime,
                                onFocused = { focusRestore.record(cardFocus) },
                                onLongClick = {
                                    focusRestore.record(cardFocus)
                                    val clickNowSec = System.currentTimeMillis() / 1000L
                                    when {
                                        g.hasTvMultiViewAction(state) || g.feeds.size > 1 -> broadcastPickerGame = g
                                        !g.isLive && !g.isCompleted && g.startTs > clickNowSec -> {
                                            val rem = state.reminders.firstOrNull { it.gameId == g.gameId }
                                            if (rem != null) {
                                                viewModel.cancelReminder(rem.reminderId)
                                            } else {
                                                val topId = g.feeds.getOrNull(selectHealthyFeedIndex(g.feeds, state.unhealthyChannelIds))?.channelId.orEmpty()
                                                viewModel.scheduleReminder(
                                                    title = g.title.ifBlank { g.shortTitle },
                                                    subtitle = g.broadcastNetworks.firstOrNull().orEmpty(),
                                                    channelId = topId,
                                                    gameId = g.gameId,
                                                    triggerEpochSec = g.startTs,
                                                )
                                            }
                                        }
                                        g.isCompleted && !replaysLocked -> viewModel.openGameReplayIfAvailable(g)
                                    }
                                },
                                onClick = {
                                    focusRestore.record(cardFocus)
                                    val bestIdx = selectHealthyFeedIndex(g.feeds, state.unhealthyChannelIds)
                                    val topFeed = g.feeds.getOrNull(bestIdx)
                                    val allOffline = g.feeds.isNotEmpty() && g.feeds.all { it.channelId in state.unhealthyChannelIds }
                                    val actionKind = GameScorecardPolicy.resolvePrimaryActionKind(g, topFeed, allOffline)
                                    when {
                                        actionKind == PrimaryActionKind.WATCH_REPLAY && !replaysLocked -> viewModel.openGameReplayIfAvailable(g)
                                        g.feeds.size > 1 -> broadcastPickerGame = g
                                        actionKind != PrimaryActionKind.NONE && g.feeds.isNotEmpty() -> viewModel.openGameInSinglePlayer(g, bestIdx)
                                        canShowBoxScore -> onOpenBoxScore(g)
                                        else -> viewModel.showToast(noChannelMatchedToast)
                                    }
                                },
                            )
                            if (canShowBoxScore) {
                                DialbirdActionPill(
                                    label = stringResource(Res.string.sports_box_score_button),
                                    accentTint = DialbirdAccentText,
                                    modifier = Modifier.align(Alignment.End),
                                    onClick = { onOpenBoxScore(g) },
                                )
                            }
                        }
                    }
                }
            }
            if (!state.isTvDevice) {
                PullToRefreshBox(
                    isRefreshing = state.isSyncing,
                    onRefresh = { viewModel.refreshSportsData(force = true) },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                ) { gridBody() }
            } else {
                Box(Modifier.weight(1f).fillMaxWidth()) { gridBody() }
            }
        }
    }

    broadcastPickerGame?.let { g ->
        val recIdx = selectHealthyFeedIndex(g.feeds, state.unhealthyChannelIds)
        BroadcastPickerDialog(
            title = g.title.ifBlank { g.shortTitle },
            feeds = g.feeds,
            recommendedIndex = recIdx,
            activeIndex = recIdx,
            isInPlayer = false,
            unhealthyIds = state.unhealthyChannelIds,
            onSelectFeed = { idx ->
                broadcastPickerGame = null
                viewModel.openGameInSinglePlayer(g, idx)
            },
            onOfflineSelected = { viewModel.showToast(feedOfflineToast) },
            onAddToMultiView = if (g.hasTvMultiViewAction(state)) ({
                broadcastPickerGame = null
                viewModel.addGameToMultiView(g, recIdx)
            }) else null,
            onOpenBoxScore = if ((g.isLive || g.isCompleted) && g.league.isNotBlank() && (g.espnEventId.isNotBlank() || g.gameId.isNotBlank())) ({
                broadcastPickerGame = null
                onOpenBoxScore(g)
            }) else null,
            onDismiss = { broadcastPickerGame = null },
        )
    }
}

@Composable
private fun GameReplaysTab(
    catchup: List<GameEventItem>,
    state: MainUiState,
    viewModel: DialbirdStore,
) {
    val isVoiceAvailable = LocalIsVoiceSearchAvailable.current
    val launchVoice = LocalLaunchVoiceSearch.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    var query by rememberSaveable { mutableStateOf("") }
    var replayTarget by rememberSaveable { mutableStateOf<String?>(null) }
    val restoreReplay = replayTarget.takeIf { state.pendingContentFocusRestore }
    val replayListState = rememberLazyListState()
    val continueWatchingReplays = remember(state.continueWatching, state.sportsReplays, query) {
        val q = query.trim()
        val availableReplayIds = state.sportsReplays.mapTo(HashSet()) { it.replayId }
        state.continueWatching.filter { item ->
            val typeLow = item.itemType.lowercase(Locale.ROOT)
            val isReplayItem = when (typeLow) {
                "replay", "vod" -> item.itemId in availableReplayIds
                "catchup" -> true
                else -> false
            }
            isReplayItem && (q.isEmpty() || item.title.contains(q, ignoreCase = true))
        }
    }
    val catchupGames = remember(catchup, query) {
        val q = query.trim()
        catchup
            .let { list ->
                if (q.isEmpty()) list
                else list.filter { g ->
                    g.title.contains(q, ignoreCase = true) ||
                        g.leagueLabel.contains(q, ignoreCase = true) ||
                        (g.catchupProgram?.title?.contains(q, ignoreCase = true) == true)
                }
            }
    }
    val filteredVod = remember(state.sportsReplays, query) {
        val q = query.trim()
        if (q.isEmpty()) state.sportsReplays
        else state.sportsReplays.filter {
            it.title.contains(q, ignoreCase = true) || it.categoryName.contains(q, ignoreCase = true)
        }
    }

    val replayMissing = state.pendingContentFocusRestore &&
        continueWatchingReplays.none { "cw_${it.itemKey}" == restoreReplay } &&
        catchupGames.none { "cu_${it.gameId}" == restoreReplay } &&
        filteredVod.none { it.replayId == restoreReplay }
    val cwRowState = rememberLazyListState()
    LaunchedEffect(restoreReplay, continueWatchingReplays, catchupGames, filteredVod) {
        if (restoreReplay == null) return@LaunchedEffect
        val cwIdx = continueWatchingReplays.indexOfFirst { "cw_${it.itemKey}" == restoreReplay }
        if (cwIdx >= 0) {
            replayListState.scrollToItem(1)
            cwRowState.scrollToItem(cwIdx)
            return@LaunchedEffect
        }
        val cwOffset = if (continueWatchingReplays.isNotEmpty()) 2 else 0
        val cuIndex = catchupGames.indexOfFirst { "cu_${it.gameId}" == restoreReplay }
        val vodIndex = filteredVod.indexOfFirst { it.replayId == restoreReplay }
        if (cuIndex >= 0) replayListState.scrollToItem(cwOffset + 1 + cuIndex)
        else if (vodIndex >= 0) replayListState.scrollToItem(cwOffset + (if (catchupGames.isEmpty()) 0 else 1 + catchupGames.size) + 1 + vodIndex)
    }
    val voiceSearchReplaysDesc = stringResource(Res.string.a11y_voice_search_replays)
    val voiceSearchReplaysPrompt = stringResource(Res.string.sports_voice_search_replays_prompt)
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ClubhouseTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text(stringResource(Res.string.sports_search_replays)) },
                singleLine = true,
                modifier = Modifier.weight(1f).then(restoredSportsFocus(replayMissing, viewModel)),
            )
            if (isVoiceAvailable && launchVoice != null) {
                DialbirdActionPill(
                    label = stringResource(Res.string.common_voice),
                    accentTint = DialbirdGold,
                    contentDescription = voiceSearchReplaysDesc,
                    onClick = { launchVoice(voiceSearchReplaysPrompt) { spoken -> query = spoken } },
                )
            }
            if (query.isNotBlank()) {
                DialbirdActionPill(stringResource(Res.string.common_clear)) { query = "" }
            }
        }

        if (continueWatchingReplays.isEmpty() && catchupGames.isEmpty() && filteredVod.isEmpty()) {
            DialbirdInfoCard(
                title = stringResource(if (query.isBlank()) Res.string.sports_no_replays_title else Res.string.sports_no_matching_replays_title),
                body = stringResource(if (query.isBlank()) Res.string.sports_no_replays_body else Res.string.sports_no_matching_replays_body),
                actionLabel = stringResource(if (query.isBlank()) Res.string.sports_manage_sources else Res.string.sports_clear_search),
                onAction = { if (query.isBlank()) viewModel.selectSection(NavSection.SETTINGS) else query = "" },
            )
            return
        }

        LazyColumn(
            state = replayListState,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 28.dp),
        ) {
            if (continueWatchingReplays.isNotEmpty()) {
                item(key = "cw_header", contentType = "replays_header") {
                    Text(
                        stringResource(Res.string.sports_continue_watching),
                        color = DialbirdAccentText,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                item(key = "cw_row", contentType = "replays_cw_row") {
                    LazyRow(state = cwRowState, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(continueWatchingReplays, key = { "cw_${it.itemKey}" }, contentType = { "cw_card" }) { item ->
                            val frac = if (item.durationMs > 0L) {
                                (item.positionMs.toFloat() / item.durationMs.toFloat()).coerceIn(0f, 1f)
                            } else 0f
                            val isCatchup = item.itemType.equals("catchup", ignoreCase = true)
                            val cwTargetKey = "cw_${item.itemKey}"
                            DialbirdDoubleRingCard(
                                modifier = Modifier.width(248.dp).then(restoredSportsFocus(restoreReplay == cwTargetKey, viewModel)),
                                onClick = {
                                    replayTarget = cwTargetKey
                                    viewModel.openContinueWatchingItem(item)
                                },
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = item.title,
                                        color = DialbirdWhite,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        DialbirdMetadataTag(
                                            text = stringResource(if (isCatchup) Res.string.common_catchup else Res.string.common_replay),
                                            tint = if (isCatchup) DialbirdLiveGreen else DialbirdAccentText,
                                        )
                                        val timeLabel = if (item.durationMs > 0L) {
                                            "${LocaleFormatters.formatDuration(item.positionMs, isRtl)} / ${LocaleFormatters.formatDuration(item.durationMs, isRtl)}"
                                        } else {
                                            LocaleFormatters.formatDuration(item.positionMs, isRtl)
                                        }
                                        Text(
                                            text = timeLabel,
                                            color = DialbirdTextMuted,
                                            style = TabularTextStyle,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                        )
                                    }
                                    if (item.durationMs > 0L) {
                                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .height(3.dp)
                                                    .clip(SportsProgressShape)
                                                    .background(DialbirdCardDivider),
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxWidth(frac)
                                                        .fillMaxHeight()
                                                        .background(com.dialbird.app.ui.theme.DialbirdAccentText),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (catchupGames.isNotEmpty()) {
                item(key = "cu_header") {
                    Text(
                        stringResource(Res.string.sports_catchup_game_replays),
                        color = DialbirdAccentText,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                itemsIndexed(catchupGames, key = { idx, g -> "cu_${g.gameId}_$idx" }) { _, g ->
                    DialbirdDoubleRingCard(modifier = restoredSportsFocus(restoreReplay == "cu_${g.gameId}", viewModel), onClick = { replayTarget = "cu_${g.gameId}"; viewModel.openGameReplayIfAvailable(g) }) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                                Text(g.title, color = DialbirdWhite, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val leagueLabel = DialbirdStringMappers.localizedLeagueLabel(g.league, g.leagueLabel)
                                Text(
                                    text = "$leagueLabel · ${g.catchupProgram?.title.orEmpty()}",
                                    color = DialbirdTextMuted,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            DialbirdMetadataTag(stringResource(Res.string.common_catchup), DialbirdLiveGreen)
                        }
                    }
                }
            }
            if (filteredVod.isNotEmpty()) {
                item(key = "vod_header", contentType = "replays_header") {
                    Text(
                        stringResource(Res.string.sports_provider_replay_archive, filteredVod.size),
                        color = DialbirdAccentText,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                items(filteredVod, key = { it.replayId }, contentType = { "vod_replay_card" }) { rep: SportsReplayEntity ->
                    val progress = state.progressByKey[PlaybackProgressEntity.buildKey("replay", rep.replayId)]
                    DialbirdDoubleRingCard(modifier = restoredSportsFocus(restoreReplay == rep.replayId, viewModel), onClick = { replayTarget = rep.replayId; viewModel.openSportsReplay(rep) }) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(rep.title, color = DialbirdWhite, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(rep.categoryName, color = DialbirdTextMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (progress != null && progress.durationMs > 0L && progress.positionMs >= 5_000L) {
                                    val frac = (progress.positionMs.toFloat() / progress.durationMs.toFloat()).coerceIn(0f, 1f)
                                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth(0.6f)
                                                .height(3.dp)
                                                .clip(SportsProgressShape)
                                                .background(DialbirdCardDivider),
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth(frac)
                                                    .fillMaxHeight()
                                                    .background(com.dialbird.app.ui.theme.DialbirdAccentText),
                                            )
                                        }
                                    }
                                }
                            }
                            // UI-P2-07 & UI-P1-09: Clean localized replay badge with WCAG AA DialbirdAccentText (no raw MP4/MKV/TS).
                            DialbirdMetadataTag(stringResource(Res.string.common_replay), DialbirdAccentText)
                        }
                    }
                }
            }
        }
    }
}

private fun GameEventItem.hasTvMultiViewAction(state: MainUiState): Boolean =
    state.isTvDevice && isLive && state.multiViewBudget.isMultiViewSupported &&
        !state.cast.isConnectingOrConnected && feeds.any { it.channelId !in state.unhealthyChannelIds }

@Composable
private fun GameScorecard(
    game: GameEventItem,
    unhealthyIds: Set<String> = emptySet(),
    includeDateForScheduled: Boolean = false,
    sportDisambiguationLabel: String? = null,
    matchedTeamNames: List<String> = emptyList(),
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    use24Hour: Boolean = false,
    modifier: Modifier = Modifier,
    onFocused: () -> Unit = {},
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val liveRailColor = DialbirdLiveGreen
    val isTv = com.dialbird.app.ui.theme.LocalIsTvDevice.current
    val bestIdx = remember(game.feeds, unhealthyIds) { selectHealthyFeedIndex(game.feeds, unhealthyIds) }
    val topFeed = game.feeds.getOrNull(bestIdx)
    val allOffline = remember(game.feeds, unhealthyIds) {
        game.feeds.isNotEmpty() && game.feeds.all { it.channelId in unhealthyIds }
    }
    val statusCategory = remember(game) { GameScorecardPolicy.classifyGameStatus(game) }
    val statusText = DialbirdStringMappers.localizedGameTopStatus(game, includeDateForScheduled, activeTimeZone, use24Hour, activeLocale)
    val networkText = remember(game, topFeed) { GameScorecardPolicy.formatPrimaryNetwork(game, topFeed) }
    val awayName = remember(game.awayTeam) { GameScorecardPolicy.formatTeamDisplayName(game.awayTeam) }
    val homeName = remember(game.homeTeam) { GameScorecardPolicy.formatTeamDisplayName(game.homeTeam) }
    val awayScore = remember(game) { GameScorecardPolicy.formatTeamScore(game, isHome = false) }
    val homeScore = remember(game) { GameScorecardPolicy.formatTeamScore(game, isHome = true) }
    val awayNum = remember(awayScore) { awayScore.trim().toIntOrNull() }
    val homeNum = remember(homeScore) { homeScore.trim().toIntOrNull() }
    val hasNumericDiff = awayNum != null && homeNum != null && awayNum != homeNum
    val awayLeading = hasNumericDiff && awayNum!! > homeNum!!
    val homeLeading = hasNumericDiff && homeNum!! > awayNum!!
    val actionKind = remember(game, topFeed, allOffline) { GameScorecardPolicy.resolvePrimaryActionKind(game, topFeed, allOffline) }
    val actionLabel = primaryActionDisplayLabel(actionKind)

    val liveRailMod = if (statusCategory == GameStatusCategory.LIVE) {
        Modifier.drawWithCache {
            val railW = 3.dp.toPx()
            val x = if (isRtl) size.width - railW else 0f
            val railOrigin = Offset(x, 0f)
            val railSize = Size(railW, size.height)
            onDrawBehind {
                drawRect(color = liveRailColor, topLeft = railOrigin, size = railSize)
            }
        }
    } else {
        Modifier
    }

    DialbirdDoubleRingCard(
        modifier = modifier.heightIn(min = 128.dp),
        onFocused = onFocused,
        onLongClick = onLongClick,
        longClickLabel = stringResource(Res.string.sports_card_options),
        onClick = onClick,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(liveRailMod)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f, fill = false),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DialbirdMetadataTag(
                        text = statusText,
                        tint = when (statusCategory) {
                            GameStatusCategory.LIVE -> DialbirdLiveGreen
                            GameStatusCategory.POSTPONED, GameStatusCategory.CANCELED -> DialbirdRose
                            else -> DialbirdTextMuted
                        },
                    )
                    if (!sportDisambiguationLabel.isNullOrBlank()) {
                        DialbirdMetadataTag(text = DialbirdStringMappers.localizedSportDisambiguationLabel(sportDisambiguationLabel), tint = DialbirdAccentText)
                    } else if (matchedTeamNames.size >= 2) {
                        val vsTag = if (matchedTeamNames.size == 2) {
                            stringResource(Res.string.sports_vs_joiner, matchedTeamNames[0], matchedTeamNames[1])
                        } else {
                            matchedTeamNames.joinToString(" · ")
                        }
                        DialbirdMetadataTag(text = vsTag, tint = DialbirdAccentText)
                    }
                }
                if (networkText.isNotBlank()) {
                    // UI-P1-09: Use DialbirdAccentText instead of DialbirdGold directly for text (passes WCAG AA on focused dark cards).
                    Text(
                        text = networkText,
                        color = DialbirdAccentText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (isTv && awayName.isNotBlank() && homeName.isNotBlank()) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MatchupTeam(awayName, game.awayTeam.abbreviation, Modifier.weight(1f))
                    Text(
                        if (awayNum != null && homeNum != null) "$awayScore – $homeScore" else stringResource(Res.string.common_vs),
                        color = DialbirdWhite,
                        style = TabularTextStyle,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                    MatchupTeam(homeName, game.homeTeam.abbreviation, Modifier.weight(1f))
                }
            } else Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (homeName.isBlank() && awayName.isBlank()) {
                    Text(game.title, color = DialbirdWhite, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                } else {
                    ScorecardTeamRow(
                        teamName = awayName,
                        score = awayScore,
                        isLive = game.isLive,
                        isLeading = awayLeading,
                        isTrailingFinal = game.isCompleted && homeLeading,
                    )
                    ScorecardTeamRow(
                        teamName = homeName,
                        score = homeScore,
                        isLive = game.isLive,
                        isLeading = homeLeading,
                        isTrailingFinal = game.isCompleted && awayLeading,
                    )
                }
            }

            Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = actionLabel,
                    color = when (actionKind) {
                        PrimaryActionKind.WATCH_LIVE -> DialbirdLiveGreen
                        PrimaryActionKind.TUNE_PREGAME,
                        PrimaryActionKind.WATCH_REPLAY,
                        PrimaryActionKind.VIEW_BROADCASTS -> DialbirdAccentText
                        else -> DialbirdTextSubtle
                    },
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
                val detail = when {
                    allOffline -> stringResource(Res.string.sports_feed_offline)
                    game.feeds.size > 1 -> stringResource(Res.string.sports_action_broadcasts_count, game.feeds.size)
                    topFeed != null -> {
                        val cand = topFeed.callSign.ifBlank { topFeed.network.ifBlank { topFeed.title } }.trim()
                        if (cand.equals(networkText, ignoreCase = true)) "" else cand
                    }
                    else -> ""
                }
                if (detail.isNotBlank()) {
                    Text(
                        text = detail,
                        color = DialbirdTextMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
        }
    }
}


@Composable
private fun MatchupTeam(name: String, abbreviation: String, modifier: Modifier = Modifier) {
    val palette = com.dialbird.app.ui.theme.LocalDialbirdColors.current
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            Modifier.size(40.dp).clip(androidx.compose.foundation.shape.CircleShape).background(palette.pillIdle),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                abbreviation.ifBlank { name.take(3) },
                color = palette.accentText,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
        }
        Text(
            name,
            color = palette.textPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ScorecardTeamRow(
    teamName: String,
    score: String,
    isLive: Boolean,
    isLeading: Boolean = false,
    isTrailingFinal: Boolean = false,
) {
    val nameColor = if (isTrailingFinal) DialbirdTextMuted else DialbirdWhite
    val nameWeight = if (isTrailingFinal) FontWeight.Medium else FontWeight.Bold
    val scoreColor = when {
        isLive && isLeading -> DialbirdLiveGreen
        isLive -> DialbirdWhite
        isTrailingFinal -> DialbirdTextMuted
        else -> DialbirdWhite
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = teamName,
            color = nameColor,
            fontSize = 14.sp,
            fontWeight = nameWeight,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        // UI-P1-07: widthIn(min = 44.dp) prevents 3-digit NBA/CFB scores from clipping at 1.5x-2.0x font scale.
        Text(
            text = score,
            color = scoreColor,
            style = TabularTextStyle,
            fontSize = 15.sp,
            fontWeight = if (isTrailingFinal) FontWeight.Medium else FontWeight.Bold,
            textAlign = TextAlign.End,
            maxLines = 1,
            modifier = Modifier.widthIn(min = 44.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BroadcastPickerDialog(
    title: String,
    feeds: List<GameFeedOption>,
    recommendedIndex: Int,
    activeIndex: Int,
    isInPlayer: Boolean = true,
    unhealthyIds: Set<String> = emptySet(),
    onSelectFeed: (Int) -> Unit,
    onOfflineSelected: () -> Unit = {},
    onAddToMultiView: (() -> Unit)? = null,
    onOpenBoxScore: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val isTv = com.dialbird.app.ui.theme.LocalIsTvDevice.current
    val activeFocusRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val safeActive = activeIndex.coerceIn(0, (feeds.size - 1).coerceAtLeast(0))
    val targetIdx = if (isInPlayer) safeActive else recommendedIndex.coerceIn(0, (feeds.size - 1).coerceAtLeast(0))
    val hasFooterActions = onAddToMultiView != null || onOpenBoxScore != null

    AdaptiveDialogScaffold(
        title = stringResource(Res.string.sports_choose_broadcast),
        onDismissRequest = onDismiss,
        maxWidth = 560.dp,
        closeFocusRequester = activeFocusRequester.takeIf { feeds.isEmpty() },
        initialFocusRequester = activeFocusRequester.takeIf { feeds.isEmpty() },
        autoFocusCloseOnTv = feeds.isEmpty(),
        footer = if (hasFooterActions) ({
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (onOpenBoxScore != null) {
                    DialbirdActionPill(
                        label = stringResource(Res.string.sports_box_score_button),
                        accentTint = DialbirdAccentText,
                        onClick = onOpenBoxScore,
                    )
                }
                if (onAddToMultiView != null) {
                    DialbirdActionPill(stringResource(Res.string.sports_add_multiview), onClick = onAddToMultiView)
                }
            }
        }) else null,
    ) {
        Text(title, color = DialbirdTextMuted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)

        val isKeyboardMode = androidx.compose.ui.platform.LocalInputModeManager.current.inputMode == androidx.compose.ui.input.InputMode.Keyboard
        LaunchedEffect(isTv, isKeyboardMode, targetIdx, feeds.size) {
            if (feeds.isNotEmpty()) {
                listState.scrollToItem(targetIdx)
                if (isTv || isKeyboardMode) {
                    androidx.compose.runtime.withFrameNanos { }
                    runCatching { activeFocusRequester.requestFocus() }
                }
            }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(feeds, key = { idx, f -> "${f.channelId}_$idx" }, contentType = { _, _ -> "broadcast_feed" }) { idx, feed ->
                val isCurrent = isInPlayer && idx == safeActive
                val isOffline = feed.channelId in unhealthyIds
                val isRec = !isOffline && idx == recommendedIndex
                val dimmed = isOffline && !isCurrent
                DialbirdDoubleRingCard(
                    modifier = Modifier.fillMaxWidth().let {
                        if (idx == targetIdx) it.focusRequester(activeFocusRequester) else it
                    },
                    onClick = {
                        if (dimmed) onOfflineSelected() else onSelectFeed(idx)
                    },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f).padding(end = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                text = feed.title,
                                color = if (dimmed) DialbirdTextMuted else DialbirdWhite,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                if (isOffline) DialbirdMetadataTag(stringResource(Res.string.common_offline), DialbirdRose)
                                if (isCurrent) DialbirdMetadataTag(stringResource(Res.string.sports_active_check), DialbirdLiveGreen)
                                else if (isRec) DialbirdMetadataTag(stringResource(Res.string.sports_recommended_badge), DialbirdAccentText)
                                DialbirdMetadataTag(DialbirdStringMappers.localizedFeedBadgeLabel(feed), confidenceColor(feed.carriageConfidence))
                                DialbirdMetadataTag(ChannelDirectoryPolicy.formatQualityBadge(feed.heightPx, feed.fpsTier), DialbirdTextMuted)
                            }
                        }
                        if (!isCurrent && !isOffline) {
                            Text(
                                text = stringResource(Res.string.common_watch),
                                color = if (isRec) DialbirdAccentText else DialbirdTextMuted,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun TeamScheduleDialog(
    team: MyTeamCard,
    unhealthyIds: Set<String>,
    reminders: List<ReminderEntity>,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    replaysLocked: Boolean = false,
    onSelectGame: (GameEventItem, Int) -> Unit,
    onOpenReplay: (GameEventItem) -> Unit,
    onChooseBroadcast: (GameEventItem) -> Unit,
    onToggleReminder: (GameEventItem, String, ReminderEntity?) -> Unit,
    onDismiss: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    // UI-P2-01: Derive team schedule & kickoff statuses from ticking LocalMinuteClockEpoch instead of stale remember(team).
    val nowSec = LocalMinuteClockEpoch.current / 1000L
    val remindersByGame = remember(reminders) { reminders.asReversed().associateBy { it.gameId } }
    val games = remember(team, nowSec / 60L) { MyTeamsSchedulePolicy.collectTeamUpcomingGames(team, nowSec) }
    val closeFocus = remember { FocusRequester() }
    // UI-P0-13: AdaptiveDialogScaffold with initial TV focus on Close & heading semantics.
    AdaptiveDialogScaffold(
        title = team.displayName,
        onDismissRequest = onDismiss,
        maxWidth = 620.dp,
        closeFocusRequester = closeFocus,
        initialFocusRequester = closeFocus,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            LocalVectorBadge(team.badgeCode, team.primaryColor, team.accentColor, 40.dp)
            Text(pluralStringResource(Res.plurals.sports_team_games_count, games.size, games.size), color = DialbirdTextMuted, fontSize = 12.sp)
        }
        if (games.isEmpty()) {
            Text(stringResource(Res.string.sports_no_upcoming_for_team, team.displayName), color = DialbirdTextMuted, fontSize = 14.sp)
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(games, key = { it.gameId }, contentType = { "team_schedule_game" }) { g ->
                    val bestIdx = selectHealthyFeedIndex(g.feeds, unhealthyIds)
                    val topFeed = g.feeds.getOrNull(bestIdx)
                    val allOffline = g.feeds.isNotEmpty() && g.feeds.all { it.channelId in unhealthyIds }
                    val statusCategory = GameScorecardPolicy.classifyGameStatus(g)
                    val actionKind = GameScorecardPolicy.resolvePrimaryActionKind(g, topFeed, allOffline)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(SportsSubTabShape)
                            .background(DialbirdObsidian)
                            .border(1.dp, DialbirdCardDivider, SportsSubTabShape)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            DialbirdMetadataTag(
                                DialbirdStringMappers.localizedGameTopStatus(g, true, activeTimeZone, use24Hour, activeLocale),
                                when (statusCategory) {
                                    GameStatusCategory.LIVE -> DialbirdLiveGreen
                                    GameStatusCategory.POSTPONED, GameStatusCategory.CANCELED -> DialbirdRose
                                    else -> DialbirdAccentText
                                },
                            )
                            val net = GameScorecardPolicy.formatPrimaryNetwork(g, topFeed)
                            if (net.isNotBlank()) DialbirdMetadataTag(net, DialbirdTextMuted)
                        }
                        Text(
                            text = stringResource(
                                Res.string.sports_matchup_at,
                                GameScorecardPolicy.formatTeamDisplayName(g.awayTeam),
                                GameScorecardPolicy.formatTeamDisplayName(g.homeTeam),
                            ),
                            color = DialbirdWhite,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            when {
                                actionKind == PrimaryActionKind.WATCH_REPLAY && !replaysLocked -> {
                                    DialbirdActionPill(primaryActionDisplayLabel(actionKind), selected = true, accentTint = DialbirdGold) { onOpenReplay(g) }
                                }
                                actionKind != PrimaryActionKind.NONE && g.feeds.isNotEmpty() && !allOffline -> {
                                    DialbirdActionPill(
                                        label = primaryActionDisplayLabel(actionKind),
                                        selected = true,
                                        accentTint = if (actionKind == PrimaryActionKind.WATCH_LIVE) DialbirdLiveGreen else DialbirdGold,
                                    ) { onSelectGame(g, bestIdx) }
                                    if (g.feeds.size > 1) {
                                        DialbirdActionPill(stringResource(Res.string.sports_action_broadcasts_count, g.feeds.size)) { onChooseBroadcast(g) }
                                    }
                                }
                                else -> {
                                    DialbirdMetadataTag(primaryActionDisplayLabel(PrimaryActionKind.NONE), DialbirdTextMuted)
                                }
                            }
                            if (!g.isLive && !g.isCompleted && g.startTs > nowSec) {
                                val rem = remindersByGame[g.gameId]
                                DialbirdActionPill(
                                    label = stringResource(if (rem != null) Res.string.sports_reminder_short_check else Res.string.sports_remind_me),
                                    selected = rem != null,
                                    accentTint = DialbirdGold,
                                ) { onToggleReminder(g, topFeed?.channelId.orEmpty(), rem) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SportsSubTabItem(
    tab: SportsSubTab,
    active: Boolean,
    onSelect: () -> Unit,
) {
    SportsTopTabItem(
        label = stringResource(tab.shortLabelRes()),
        active = active,
        onSelect = onSelect,
    )
}

@Composable
private fun SportsTopTabItem(
    label: String,
    active: Boolean,
    onSelect: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val indication = LocalIndication.current
    Box(
        Modifier.defaultMinSize(minHeight = 48.dp, minWidth = 48.dp)
            .clip(SportsSubTabShape)
            .background(if (focused) DialbirdCardSurfaceFocused else Color.Transparent)
            // UI-P2-02: Unified ClubhouseFocus border instead of solid white border.
            .border(if (focused) 2.5.dp else 0.dp, if (focused) ClubhouseFocus else Color.Transparent, SportsSubTabShape)
            .onFocusChanged { focused = it.isFocused }
            .selectable(
                selected = active,
                interactionSource = interactionSource,
                indication = indication,
                role = Role.Tab,
                onClick = onSelect,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = label,
                color = if (active || focused) DialbirdWhite else DialbirdTextMuted,
                fontSize = 15.sp,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            )
            Box(
                Modifier
                    .width(32.dp)
                    .height(3.dp)
                    .clip(SportsIndicatorShape)
                    .background(if (active) DialbirdAccentText else Color.Transparent),
            )
        }
    }
}

@Composable
private fun LeagueStandingsTab(
    state: MainUiState,
    standingsLeagues: List<com.dialbird.app.sports.LeagueMeta>,
    selectedLeagueKey: String,
    onSelectLeague: (String) -> Unit,
    viewModel: DialbirdStore,
) {
    LaunchedEffect(selectedLeagueKey) {
        if (selectedLeagueKey.isNotBlank()) {
            viewModel.loadLeagueStandings("", selectedLeagueKey)
        }
    }
    val standings = state.sports.standingsByLeague[selectedLeagueKey.lowercase(Locale.ROOT)]
        ?: state.sports.activeStandings?.takeIf { it.leagueKey.equals(selectedLeagueKey, ignoreCase = true) }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (standingsLeagues.isNotEmpty()) {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectableGroup()
                    .clip(SportsLeagueBarShape)
                    .background(DialbirdDrawerBlack)
                    .border(1.dp, DialbirdCardDivider, SportsLeagueBarShape),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items(standingsLeagues, key = { it.key }, contentType = { "standings_league_chip" }) { lg ->
                    DialbirdActionPill(
                        label = DialbirdStringMappers.localizedLeagueLabel(lg.key, lg.label),
                        selected = selectedLeagueKey.equals(lg.key, ignoreCase = true),
                        selectable = true,
                        accentTint = DialbirdGold,
                        maxLines = 1,
                        onClick = { onSelectLeague(lg.key) },
                    )
                }
            }
        }

        when {
            state.sports.isLoadingStandings && standings == null -> {
                Box(Modifier.fillMaxWidth().padding(vertical = 32.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = DialbirdGold)
                }
            }
            standings == null || standings.groups.isEmpty() -> {
                DialbirdInfoCard(
                    title = stringResource(Res.string.sports_standings_tab),
                    body = state.sports.standingsError ?: stringResource(Res.string.sports_no_standings),
                    actionLabel = stringResource(Res.string.common_retry),
                    onAction = {
                        if (selectedLeagueKey.isNotBlank()) {
                            viewModel.loadLeagueStandings("", selectedLeagueKey, forceRefresh = true)
                        }
                    },
                )
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(bottom = 28.dp),
                ) {
                    if (standings.seasonLabel.isNotBlank() || standings.leagueLabel.isNotBlank()) {
                        item(key = "standings_header", contentType = "standings_header") {
                            val headerText = listOfNotNull(
                                standings.leagueLabel.takeIf { it.isNotBlank() },
                                standings.seasonLabel.takeIf { it.isNotBlank() },
                            ).joinToString(" · ")
                            Text(
                                text = headerText,
                                color = DialbirdAccentText,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.semantics { heading() },
                            )
                        }
                    }
                    itemsIndexed(standings.groups, key = { idx, group -> "${idx}_${group.name}" }, contentType = { _, _ -> "standings_group" }) { _, group ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(SportsTeamDialogCardShape)
                                .background(DialbirdCardSurface)
                                .border(1.dp, DialbirdCardDivider, SportsTeamDialogCardShape)
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (group.name.isNotBlank()) {
                                Text(
                                    text = group.name,
                                    color = DialbirdWhite,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text("#", color = DialbirdTextSubtle, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(24.dp))
                                Text(stringResource(Res.string.sports_standings_col_team), color = DialbirdTextSubtle, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                Text(stringResource(Res.string.sports_standings_col_wl), color = DialbirdTextSubtle, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(58.dp), textAlign = TextAlign.End)
                                Text(stringResource(Res.string.sports_standings_col_pct), color = DialbirdTextSubtle, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(46.dp), textAlign = TextAlign.End)
                                Text(stringResource(Res.string.sports_standings_col_gb), color = DialbirdTextSubtle, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(38.dp), textAlign = TextAlign.End)
                            }
                            Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
                            group.entries.forEachIndexed { idx, row ->
                                val wl = if (row.ties.isNotBlank() && row.ties != "0") {
                                    "${row.wins}-${row.losses}-${row.ties}"
                                } else {
                                    "${row.wins}-${row.losses}"
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = (row.seed ?: (idx + 1)).toString(),
                                        color = DialbirdTextMuted,
                                        style = TabularTextStyle,
                                        fontSize = 12.sp,
                                        modifier = Modifier.width(24.dp),
                                    )
                                    Text(
                                        text = row.teamName.ifBlank { row.abbreviation },
                                        color = DialbirdWhite,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = wl.ifBlank { "—" },
                                        color = DialbirdWhite,
                                        style = TabularTextStyle,
                                        fontSize = 12.sp,
                                        textAlign = TextAlign.End,
                                        modifier = Modifier.width(58.dp),
                                    )
                                    Text(
                                        text = row.winPercent.ifBlank { "—" },
                                        color = DialbirdTextMuted,
                                        style = TabularTextStyle,
                                        fontSize = 12.sp,
                                        textAlign = TextAlign.End,
                                        modifier = Modifier.width(46.dp),
                                    )
                                    Text(
                                        text = row.gamesBack.ifBlank { "—" },
                                        color = DialbirdTextMuted,
                                        style = TabularTextStyle,
                                        fontSize = 12.sp,
                                        textAlign = TextAlign.End,
                                        modifier = Modifier.width(38.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BoxScoreDialog(
    game: GameEventItem,
    sportsState: com.dialbird.app.SportsHubUiState,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    val eventId = game.espnEventId.ifBlank { game.gameId }
    val boxScore = sportsState.boxScoresByEventId[eventId]
        ?: sportsState.activeBoxScore?.takeIf { it.espnEventId == eventId || it.gameId == game.gameId }
    val closeFocus = remember { FocusRequester() }

    AdaptiveDialogScaffold(
        title = stringResource(Res.string.sports_box_score_title),
        onDismissRequest = onDismiss,
        maxWidth = 640.dp,
        closeFocusRequester = closeFocus,
        autoFocusCloseOnTv = true,
        footer = {
            DialbirdActionPill(
                label = stringResource(Res.string.common_refresh),
                accentTint = DialbirdGold,
                enabled = !sportsState.isLoadingBoxScore,
                onClick = onRefresh,
            )
        },
    ) {
        Text(
            text = listOfNotNull(
                game.title.ifBlank { game.shortTitle }.takeIf { it.isNotBlank() },
                boxScore?.statusDetail?.takeIf { it.isNotBlank() },
            ).joinToString(" · "),
            color = DialbirdTextMuted,
            fontSize = 13.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )

        when {
            sportsState.isLoadingBoxScore && boxScore == null -> {
                Box(Modifier.fillMaxWidth().padding(vertical = 28.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = DialbirdGold)
                }
            }
            boxScore == null -> {
                Text(
                    text = sportsState.boxScoreError ?: stringResource(Res.string.sports_no_box_score),
                    color = DialbirdRose,
                    fontSize = 13.sp,
                )
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val away = boxScore.awayTeam
                    val home = boxScore.homeTeam
                    if (away != null || home != null) {
                        item(key = "box_score_header") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(SportsTeamDialogCardShape)
                                    .background(DialbirdObsidian)
                                    .border(1.dp, DialbirdCardDivider, SportsTeamDialogCardShape)
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                listOfNotNull(away, home).forEach { team ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = team.teamName.ifBlank { team.abbreviation },
                                            color = DialbirdWhite,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (team.linescores.isNotEmpty()) {
                                            Text(
                                                text = team.linescores.joinToString("  "),
                                                color = DialbirdTextMuted,
                                                style = TabularTextStyle,
                                                fontSize = 12.sp,
                                                modifier = Modifier.padding(horizontal = 8.dp),
                                            )
                                        }
                                        Text(
                                            text = team.score.ifBlank { "—" },
                                            color = DialbirdLiveGreen,
                                            style = TabularTextStyle,
                                            fontSize = 16.sp,
                                            fontWeight = FontWeight.Bold,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (boxScore.leadersSummary.isNotEmpty()) {
                        item(key = "box_leaders") {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                boxScore.leadersSummary.forEach { line ->
                                    Text(text = line, color = DialbirdAccentText, fontSize = 12.sp)
                                }
                            }
                        }
                    }

                    listOfNotNull(away, home).forEachIndexed { teamIdx, team ->
                        if (team.teamStats.isNotEmpty()) {
                            item(key = "team_stats_$teamIdx") {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(SportsTeamDialogCardShape)
                                        .background(DialbirdCardSurface)
                                        .border(1.dp, DialbirdCardDivider, SportsTeamDialogCardShape)
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = team.teamName.ifBlank { team.abbreviation },
                                        color = DialbirdWhite,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                    team.teamStats.forEach { stat ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text(stat.label.ifBlank { stat.name }, color = DialbirdTextMuted, fontSize = 12.sp)
                                            Text(stat.displayValue, color = DialbirdWhite, style = TabularTextStyle, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                            }
                        }
                        team.playerCategories.forEachIndexed { catIdx, cat ->
                            if (cat.athletes.isNotEmpty()) {
                                item(key = "players_${teamIdx}_$catIdx") {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(SportsTeamDialogCardShape)
                                            .background(DialbirdCardSurface)
                                            .border(1.dp, DialbirdCardDivider, SportsTeamDialogCardShape)
                                            .padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = "${team.abbreviation.ifBlank { team.teamName }} · ${cat.name}",
                                            color = DialbirdAccentText,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Bold,
                                        )
                                        cat.athletes.take(12).forEach { player ->
                                            val jerseyPrefix = player.jersey.takeIf { it.isNotBlank() }?.let { "#$it " }.orEmpty()
                                            val posSuffix = player.position.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                                            val statSummary = player.stats.joinToString(" · ") { (k, v) -> "$k: $v" }
                                            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                                Text(
                                                    text = "$jerseyPrefix${player.displayName}$posSuffix",
                                                    color = DialbirdWhite,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                )
                                                if (statSummary.isNotBlank()) {
                                                    Text(
                                                        text = statSummary,
                                                        color = DialbirdTextMuted,
                                                        style = TabularTextStyle,
                                                        fontSize = 11.sp,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun restoredSportsFocus(restore: Boolean, viewModel: DialbirdStore): Modifier {
    val requester = remember { FocusRequester() }
    LaunchedEffect(restore, requester) {
        if (!restore) return@LaunchedEffect
        androidx.compose.runtime.withFrameNanos { }
        runCatching { requester.requestFocus() }
        viewModel.consumePendingContentFocusRestore()
    }
    return if (restore) Modifier.focusRequester(requester) else Modifier
}
