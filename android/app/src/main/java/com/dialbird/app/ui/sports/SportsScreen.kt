package com.dialbird.app.ui.sports

import com.dialbird.app.ui.AdaptiveDialog
import androidx.compose.foundation.layout.ExperimentalLayoutApi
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
import com.dialbird.app.LocalIsVoiceSearchAvailable
import com.dialbird.app.LocalLaunchVoiceSearch
import com.dialbird.app.NavSection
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import com.dialbird.app.ui.theme.PlexDrawerBlack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.dialbird.app.MainUiState
import com.dialbird.app.MainViewModel
import com.dialbird.app.R
import com.dialbird.app.SportsSubTab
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
import com.dialbird.app.ui.theme.PlexActionPill
import com.dialbird.app.ui.theme.PlexBorderSubtle
import com.dialbird.app.ui.theme.PlexCardDivider
import com.dialbird.app.ui.theme.PlexCardSurface
import com.dialbird.app.ui.theme.PlexDoubleRingCard
import com.dialbird.app.ui.theme.PlexGold
import com.dialbird.app.ui.theme.PlexInfoCard
import com.dialbird.app.ui.theme.PlexLiveGreen
import com.dialbird.app.ui.theme.PlexMetadataTag
import com.dialbird.app.ui.theme.PlexObsidian
import com.dialbird.app.ui.theme.PlexRose
import com.dialbird.app.ui.theme.PlexTextMuted
import com.dialbird.app.ui.theme.PlexTextSubtle
import com.dialbird.app.ui.theme.PlexWhite
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.confidenceColor
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.rememberEpgNowBucketSec
import kotlinx.coroutines.delay
import java.util.TimeZone

@Composable
private fun primaryActionDisplayLabel(kind: PrimaryActionKind): String =
    stringResource(DialbirdStringMappers.primaryActionLabelRes(kind))

@Composable
fun SportsScreen(
    state: MainUiState,
    viewModel: MainViewModel,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    isPhoneCompact: Boolean = false,
    onAtmosphereChange: (Color, Color) -> Unit = { _, _ -> },
) {
    val now = rememberEpgNowBucketSec()
    val availableChannels = remember(state.visibleChannels, state.sources, state.parent) {
        val sources = state.sources.filter { it.enabled }.mapTo(hashSetOf()) { it.id }
        state.visibleChannels.filter { it.sourceId in sources && state.parent.allows(it) }.associateBy { it.channelId }
    }
    val providerEvents = remember(state.providerEvents, availableChannels) {
        state.providerEvents.mapNotNull { event ->
            val feeds = event.feeds.filter { it.channelId in availableChannels }
            if (feeds.isEmpty()) null else event.copy(feeds = feeds, primaryChannelId = feeds.first().channelId)
        }
    }
    val catchup = remember(providerEvents, state.myTeams, state.games, availableChannels, state.parent, now) {
        if (state.parent.restricted && state.parent.lockReplays) emptyList() else
            (providerEvents + state.myTeams.flatMap { it.upcoming14d } + state.games).filter { event ->
                val channel = availableChannels[event.catchupChannelId]
                val program = event.catchupProgram
                event.isCompleted && channel != null && program != null &&
                    com.dialbird.app.data.config.StreamUrlResolver.isCatchupAvailable(channel, program, now)
            }.distinctBy { it.catchupChannelId to it.catchupProgram?.startEpochSec }
    }
    val hasContinueWatchingReplays = remember(state.continueWatching) {
        state.continueWatching.any {
            val t = it.itemType.lowercase(Locale.ROOT)
            t == "replay" || t == "vod" || t == "catchup"
        }
    }
    val hasReplays = catchup.isNotEmpty() || state.sportsReplays.isNotEmpty() || hasContinueWatchingReplays
    val activeTab = if (!hasReplays && state.activeSportsTab == SportsSubTab.REPLAYS) SportsSubTab.GAME_HUB else state.activeSportsTab
    LaunchedEffect(activeTab, state.activeSportsTab) {
        if (activeTab != state.activeSportsTab) viewModel.selectSportsSubTab(activeTab)
    }
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).horizontalScroll(rememberScrollState()).selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                SportsSubTab.entries.filter { it != SportsSubTab.REPLAYS || hasReplays }.forEach { tab ->
                    val active = tab == activeTab
                    var focused by remember { mutableStateOf(false) }
                    val label = stringResource(tab.shortLabelRes)
                    Box(
                        Modifier.defaultMinSize(minHeight = 48.dp, minWidth = 48.dp)
                            .border(if (focused) 2.dp else 0.dp, if (focused) PlexWhite else Color.Transparent, RoundedCornerShape(6.dp))
                            .onFocusChanged { focused = it.isFocused }
                            .selectable(selected = active, role = Role.Tab, onClick = { viewModel.selectSportsSubTab(tab) }),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(Modifier.padding(horizontal = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(label, color = if (active || focused) PlexWhite else PlexTextMuted, fontSize = 15.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
                            if (active) Box(Modifier.padding(top = 3.dp).width(24.dp).height(2.dp).background(PlexGold))
                        }
                    }
                }
            }
            PlexActionPill(stringResource(R.string.common_refresh)) { viewModel.refreshSportsData(force = true) }
        }

        when (activeTab) {
            SportsSubTab.MY_TEAMS -> MyTeamsTab(
                state = state,
                viewModel = viewModel,
                activeTimeZone = activeTimeZone,
                isPhoneCompact = isPhoneCompact,
                onAtmosphereChange = onAtmosphereChange,
            )
            SportsSubTab.GAME_HUB -> GameHubTab(
                providerEvents = providerEvents,
                state = state,
                viewModel = viewModel,
                activeTimeZone = activeTimeZone,
                isPhoneCompact = isPhoneCompact,
            )
            SportsSubTab.REPLAYS -> GameReplaysTab(
                catchup = catchup,
                state = state,
                viewModel = viewModel,
            )
        }
    }
}

@Composable
private fun MyTeamsTab(
    state: MainUiState,
    viewModel: MainViewModel,
    activeTimeZone: TimeZone,
    isPhoneCompact: Boolean,
    onAtmosphereChange: (Color, Color) -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val tomorrowLabel = stringResource(R.string.common_tomorrow)
    val noMatchingBroadcastToast = stringResource(R.string.sports_no_matching_broadcast_toast)
    val feedOfflineToast = stringResource(R.string.sports_feed_offline_toast)
    val nowSec = rememberEpgNowBucketSec()
    val schedule = remember(state.myTeams, nowSec / 60L, activeTimeZone, activeLocale, tomorrowLabel) {
        MyTeamsSchedulePolicy.buildSchedule(
            state.myTeams,
            nowSec,
            activeTimeZone,
            locale = activeLocale,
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
    var focusedTeamKey by remember { mutableStateOf(state.lastReturnedTeamKey ?: state.myTeams.firstOrNull()?.key.orEmpty()) }
    var focusedGameId by remember { mutableStateOf(state.lastReturnedGameId ?: allScheduledGames.firstOrNull()?.game?.gameId.orEmpty()) }

    LaunchedEffect(state.myTeams, allScheduledGames) {
        if (focusedTeamKey.isBlank() || state.myTeams.none { it.key == focusedTeamKey }) {
            focusedTeamKey = state.lastReturnedTeamKey?.takeIf { tk -> state.myTeams.any { it.key == tk } }
                ?: schedule.gamesToday.firstOrNull()?.matchedTeams?.firstOrNull()?.key
                ?: state.myTeams.firstOrNull()?.key
                ?: ""
        }
        if (focusedGameId.isBlank() || allScheduledGames.none { it.game.gameId == focusedGameId }) {
            focusedGameId = allScheduledGames.firstOrNull()?.game?.gameId.orEmpty()
        }
    }

    var broadcastPickerGame by remember { mutableStateOf<GameEventItem?>(null) }
    var scheduleDialogTeam by remember { mutableStateOf<MyTeamCard?>(null) }

    val activeTeam = state.myTeams.firstOrNull { it.key == focusedTeamKey } ?: state.myTeams.firstOrNull()
    val focusedGame = allScheduledGames.firstOrNull { it.game.gameId == focusedGameId }?.game
        ?: activeTeam?.let { MyTeamsSchedulePolicy.collectTeamUpcomingGames(it, nowSec).firstOrNull() }

    LaunchedEffect(activeTeam?.key) {
        if (activeTeam != null) {
            onAtmosphereChange(
                parseHexColor(activeTeam.primaryColor) ?: Color(0xFF3E2232),
                parseHexColor(activeTeam.accentColor) ?: Color(0xFF1A2A48),
            )
        }
    }

    if (state.myTeams.isEmpty()) {
        val noneEnabled = state.myTeamEntities.none { it.enabled }
        Box(restoredSportsFocus(state.pendingContentFocusRestore && (noneEnabled || state.hasLoadedScoresOnce), viewModel)) {
            PlexInfoCard(
                title = stringResource(if (!state.hasLoadedScoresOnce && !noneEnabled) R.string.sports_loading_my_teams else R.string.sports_your_teams),
                body = stringResource(if (noneEnabled) R.string.sports_choose_teams_body else R.string.sports_fetching_schedules_body),
                actionLabel = stringResource(R.string.sports_choose_teams),
                onAction = { viewModel.openOnboardingWizard(startStep = 3) },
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
    LazyColumn(
        state = outerState,
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        contentPadding = PaddingValues(bottom = 28.dp),
    ) {
        item(key = "spotlight") {
            MyTeamsSpotlightBanner(
                activeTeam = activeTeam,
                focusedGame = focusedGame,
                unhealthyIds = state.unhealthyChannelIds,
                reminders = state.reminders,
                activeTimeZone = activeTimeZone,
                use24Hour = state.use24HourTime,
                isPhoneCompact = isPhoneCompact,
                onOpenGame = { g, idx ->
                    lastTeamTarget = g.gameId
                    viewModel.openGameInSinglePlayer(g, idx, originTeamKey = activeTeam?.key)
                },
                onOpenReplay = { g ->
                    lastTeamTarget = g.gameId
                    viewModel.openGameReplayIfAvailable(g, originTeamKey = activeTeam?.key)
                },
                onChooseBroadcast = { g ->
                    lastTeamTarget = g.gameId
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
            )
        }

        item(key = "games_today") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.sports_games_today), color = PlexWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    if (schedule.gamesToday.isNotEmpty()) {
                        val liveCount = schedule.gamesToday.count { it.game.isLive }
                        PlexMetadataTag(
                            text = if (liveCount > 0) {
                                stringResource(R.string.sports_today_live_count, liveCount, schedule.gamesToday.size)
                            } else {
                                stringResource(R.string.sports_today_count, schedule.gamesToday.size)
                            },
                            tint = if (liveCount > 0) PlexLiveGreen else PlexGold,
                        )
                    }
                }
                if (schedule.gamesToday.isEmpty()) {
                    Text(
                        text = stringResource(if (!state.hasLoadedScoresOnce) R.string.sports_loading_todays_games else R.string.sports_no_games_today),
                        color = PlexTextMuted,
                        fontSize = 13.sp,
                    )
                } else {
                    val rowState = rememberLazyListState()
                    LaunchedEffect(restoreTeamTarget, schedule.gamesToday) {
                        val index = schedule.gamesToday.indexOfFirst { it.game.gameId == restoreTeamTarget }
                        if (index >= 0) rowState.scrollToItem(index)
                    }
                    LazyRow(state = rowState, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(schedule.gamesToday, key = { "today_${it.game.gameId}" }) { item ->
                            GameScorecard(
                                game = item.game,
                                unhealthyIds = state.unhealthyChannelIds,
                                includeDateForScheduled = false,
                                sportDisambiguationLabel = item.sportDisambiguationLabel,
                                matchedTeamNames = item.matchedTeams.map { it.shortName },
                                activeTimeZone = activeTimeZone,
                                use24Hour = state.use24HourTime,
                                modifier = Modifier.width(if (isPhoneCompact) 280.dp else 320.dp)
                                    .then(restoredSportsFocus(restoreTeamTarget == item.game.gameId, viewModel)),
                                onFocused = {
                                    focusedGameId = item.game.gameId
                                    item.matchedTeams.firstOrNull()?.let { focusedTeamKey = it.key }
                                },
                                onClick = {
                                    val g = item.game
                                    lastTeamTarget = g.gameId
                                    val bestIdx = selectHealthyFeedIndex(g.feeds, state.unhealthyChannelIds)
                                    val topFeed = g.feeds.getOrNull(bestIdx)
                                    val allOffline = g.feeds.isNotEmpty() && g.feeds.all { it.channelId in state.unhealthyChannelIds }
                                    val actionKind = GameScorecardPolicy.resolvePrimaryActionKind(g, topFeed, allOffline)
                                    when (actionKind) {
                                        PrimaryActionKind.WATCH_REPLAY -> viewModel.openGameReplayIfAvailable(g, item.matchedTeams.firstOrNull()?.key)
                                        PrimaryActionKind.NONE -> viewModel.showToast(noMatchingBroadcastToast)
                                        else -> viewModel.openGameInSinglePlayer(g, bestIdx, item.matchedTeams.firstOrNull()?.key)
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }

        items(schedule.next7Days, key = { "day_${it.dayKey}" }) { dayGroup ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(dayGroup.dayHeader, color = PlexWhite, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                val rowState = rememberLazyListState()
                LaunchedEffect(restoreTeamTarget, dayGroup.games) {
                    val index = dayGroup.games.indexOfFirst { it.game.gameId == restoreTeamTarget }
                    if (index >= 0) rowState.scrollToItem(index)
                }
                LazyRow(state = rowState, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(dayGroup.games, key = { "${dayGroup.dayKey}_${it.game.gameId}" }) { item ->
                        val topStatusLabel = DialbirdStringMappers.localizedGameTopStatus(
                            item.game,
                            includeDateForScheduled = true,
                            timeZone = activeTimeZone,
                            use24Hour = state.use24HourTime,
                            locale = activeLocale,
                        )
                        val scheduledToast = stringResource(R.string.sports_scheduled_toast, topStatusLabel)
                        GameScorecard(
                            game = item.game,
                            unhealthyIds = state.unhealthyChannelIds,
                            includeDateForScheduled = false,
                            sportDisambiguationLabel = item.sportDisambiguationLabel,
                            matchedTeamNames = item.matchedTeams.map { it.shortName },
                            activeTimeZone = activeTimeZone,
                            use24Hour = state.use24HourTime,
                            modifier = Modifier.width(if (isPhoneCompact) 280.dp else 320.dp)
                                    .then(restoredSportsFocus(restoreTeamTarget == item.game.gameId, viewModel)),
                            onFocused = {
                                focusedGameId = item.game.gameId
                                item.matchedTeams.firstOrNull()?.let { focusedTeamKey = it.key }
                            },
                            onClick = {
                                val g = item.game
                                lastTeamTarget = g.gameId
                                val bestIdx = selectHealthyFeedIndex(g.feeds, state.unhealthyChannelIds)
                                if (g.feeds.isNotEmpty()) {
                                    viewModel.openGameInSinglePlayer(g, bestIdx, item.matchedTeams.firstOrNull()?.key)
                                } else {
                                    viewModel.showToast(scheduledToast)
                                }
                            },
                        )
                    }
                }
            }
        }

        item(key = "all_teams_row") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.sports_all_my_teams), color = PlexWhite, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                val rowState = rememberLazyListState()
                LaunchedEffect(restoreTeamTarget, state.myTeams) {
                    val index = state.myTeams.indexOfFirst { "team_${it.key}" == restoreTeamTarget }
                    if (index >= 0) rowState.scrollToItem(index)
                }
                LazyRow(state = rowState, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(state.myTeams, key = { "team_${it.key}" }) { team ->
                        val nextOrLive = team.liveGame ?: team.nextGame
                        PlexDoubleRingCard(
                            modifier = Modifier.width(210.dp).then(restoredSportsFocus(restoreTeamTarget == "team_${team.key}", viewModel)),
                            onFocused = { focusedTeamKey = team.key },
                            onClick = { lastTeamTarget = "team_${team.key}"; scheduleDialogTeam = team },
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
                                        Text(team.displayName, color = PlexWhite, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            text = if (team.liveGame != null) {
                                                stringResource(R.string.sports_live_now)
                                            } else {
                                                pluralStringResource(R.plurals.sports_upcoming_count, team.upcoming14d.size, team.upcoming14d.size)
                                            },
                                            color = if (team.liveGame != null) PlexLiveGreen else PlexTextMuted,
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
                                        color = PlexTextMuted,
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
                viewModel.openGameInSinglePlayer(g, idx, originTeamKey = activeTeam?.key)
            },
            onOfflineSelected = { viewModel.showToast(feedOfflineToast) },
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
            isPhoneCompact = isPhoneCompact,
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
    activeTeam: MyTeamCard?,
    focusedGame: GameEventItem?,
    unhealthyIds: Set<String>,
    reminders: List<ReminderEntity>,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    isPhoneCompact: Boolean,
    onOpenGame: (GameEventItem, Int) -> Unit,
    onOpenReplay: (GameEventItem) -> Unit,
    onChooseBroadcast: (GameEventItem) -> Unit,
    onToggleReminder: (GameEventItem, String, ReminderEntity?) -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val primaryColor = parseHexColor(activeTeam?.primaryColor) ?: Color(0xFF1F2937)
    val accentColor = parseHexColor(activeTeam?.accentColor) ?: PlexGold
    val bestIdx = focusedGame?.let { selectHealthyFeedIndex(it.feeds, unhealthyIds) } ?: 0
    val topFeed = focusedGame?.feeds?.getOrNull(bestIdx)
    val allOffline = focusedGame != null && focusedGame.feeds.isNotEmpty() && focusedGame.feeds.all { it.channelId in unhealthyIds }
    val actionKind = focusedGame?.let { GameScorecardPolicy.resolvePrimaryActionKind(it, topFeed, allOffline) } ?: PrimaryActionKind.NONE
    val bannerColors = if (isRtl) {
        listOf(PlexCardSurface, primaryColor.copy(alpha = 0.14f))
    } else {
        listOf(primaryColor.copy(alpha = 0.14f), PlexCardSurface)
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(
                Brush.horizontalGradient(
                    colors = bannerColors,
                )
            )
            .border(1.dp, accentColor.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
            .padding(if (isPhoneCompact) 14.dp else 18.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (activeTeam != null) {
                    LocalVectorBadge(activeTeam.badgeCode, activeTeam.primaryColor, activeTeam.accentColor, 40.dp)
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = focusedGame?.title ?: activeTeam?.displayName ?: stringResource(R.string.nav_sports_my_teams),
                        color = PlexWhite,
                        fontSize = if (isPhoneCompact) 16.sp else 19.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (focusedGame != null) {
                        val net = GameScorecardPolicy.formatPrimaryNetwork(focusedGame, topFeed)
                        val stat = DialbirdStringMappers.localizedGameTopStatus(focusedGame, true, activeTimeZone, use24Hour, activeLocale)
                        val feedName = topFeed?.title?.let { " · $it" }.orEmpty()
                        Text(
                            text = listOfNotNull(stat, net.takeIf { it.isNotBlank() }).joinToString(" · ") + feedName,
                            color = PlexTextMuted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (focusedGame != null) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    when (actionKind) {
                        PrimaryActionKind.WATCH_REPLAY -> {
                            PlexActionPill(
                                label = stringResource(R.string.sports_action_watch_replay_title),
                                selected = true,
                                accentTint = PlexGold,
                                onClick = { onOpenReplay(focusedGame) },
                            )
                        }
                        PrimaryActionKind.WATCH_LIVE,
                        PrimaryActionKind.TUNE_PREGAME,
                        PrimaryActionKind.VIEW_BROADCASTS -> {
                            if (focusedGame.feeds.isNotEmpty() && !allOffline) {
                                PlexActionPill(
                                    label = primaryActionDisplayLabel(actionKind),
                                    selected = true,
                                    accentTint = if (actionKind == PrimaryActionKind.WATCH_LIVE) PlexLiveGreen else PlexGold,
                                    onClick = { onOpenGame(focusedGame, bestIdx) },
                                )
                            }
                        }
                        else -> Unit
                    }
                    if (focusedGame.feeds.size > 1) {
                        PlexActionPill(
                            label = stringResource(R.string.sports_action_broadcasts_count, focusedGame.feeds.size),
                            onClick = { onChooseBroadcast(focusedGame) },
                        )
                    }
                    val nowSec = System.currentTimeMillis() / 1000L
                    if (!focusedGame.isLive && !focusedGame.isCompleted && focusedGame.startTs > nowSec) {
                        val existingRem = reminders.firstOrNull { it.gameId == focusedGame.gameId }
                        val chId = topFeed?.channelId.orEmpty()
                        PlexActionPill(
                            label = stringResource(if (existingRem != null) R.string.sports_reminder_set_check else R.string.guide_set_reminder),
                            selected = existingRem != null,
                            accentTint = PlexGold,
                            onClick = { onToggleReminder(focusedGame, chId, existingRem) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GameHubTab(
    providerEvents: List<GameEventItem>,
    state: MainUiState,
    viewModel: MainViewModel,
    activeTimeZone: TimeZone,
    isPhoneCompact: Boolean,
) {
    var broadcastPickerGame by remember { mutableStateOf<GameEventItem?>(null) }
    val gridState = rememberLazyGridState()
    val restoreGame = state.lastReturnedGameId.takeIf { state.pendingContentFocusRestore }
    val leagueRowState = rememberLazyListState()
    val events = remember(state.games, state.selectedLeague, providerEvents) {
        if (state.selectedLeague != "all") state.games else {
            val namedFeeds = state.games.flatMap { game -> game.feeds.filter { it.carriageConfidence == "live_event" }.map { it.channelId } }.toSet()
            val listings = providerEvents.filter { !it.isCompleted && (it.startTs > 0 || it.feeds.none { f -> f.channelId in namedFeeds }) }
            (listings + state.games).sortedWith(compareBy<GameEventItem> { !it.isLive }.thenBy { it.isCompleted }
                .thenBy { if (it.startTs == 0L) Long.MAX_VALUE else it.startTs })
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

    val noChannelMatchedToast = stringResource(R.string.sports_no_channel_matched_toast)
    val feedOfflineToast = stringResource(R.string.sports_feed_offline_toast)
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        LazyRow(
            state = leagueRowState,
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(PlexDrawerBlack)
                .border(1.dp, PlexBorderSubtle, RoundedCornerShape(10.dp))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item {
                PlexActionPill(
                    label = stringResource(R.string.sports_all_events),
                    modifier = restoredSportsFocus(restoreLeague, viewModel),
                    selected = state.selectedLeague == "all",
                    onClick = { viewModel.selectLeague("all") },
                )
            }
            items(visibleLeagues, key = { it.key }) { lg ->
                PlexActionPill(
                    label = DialbirdStringMappers.localizedLeagueLabel(lg.key, lg.label),
                    selected = state.selectedLeague == lg.key,
                    accentTint = PlexGold,
                    onClick = { viewModel.selectLeague(lg.key) },
                )
            }
        }

        if (visibleLeagues.isNotEmpty() && state.selectedLeague == "cfb") {
            val cfbFilters = listOf(
                "top25" to stringResource(R.string.sports_cfb_top25),
                "sec" to stringResource(R.string.sports_cfb_sec),
                "live" to stringResource(R.string.sports_cfb_live),
                "all" to stringResource(R.string.sports_cfb_all),
            )
            Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                cfbFilters.forEach { (k, lbl) ->
                    PlexActionPill(
                        label = lbl,
                        selected = state.selectedSubfilter == k,
                        accentTint = PlexGold,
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
        val lastUpdateSentence = lastUpdate?.let { stringResource(R.string.sports_scores_last_update, it) }
        if (visibleLeagues.isNotEmpty() && state.scoresStale && state.games.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    listOfNotNull(stringResource(R.string.sports_scores_stale_notice), lastUpdateSentence).joinToString(" "),
                    color = com.dialbird.app.ui.theme.PlexAccentText, fontSize = 13.sp, modifier = Modifier.weight(1f),
                )
                PlexActionPill(stringResource(R.string.common_retry)) { viewModel.refreshSportsData(force = true) }
            }
        }
        if (visibleLeagues.isEmpty() && events.isEmpty()) {
            PlexInfoCard(
                title = stringResource(R.string.sports_no_events_title),
                body = stringResource(R.string.sports_no_events_body),
                actionLabel = stringResource(R.string.sports_choose_leagues),
                onAction = { viewModel.openOnboardingWizard(startStep = 2) },
            )
        } else if (events.isEmpty()) {
            if (!state.hasLoadedScoresOnce && !state.scoresStale) {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = if (isPhoneCompact) 300.dp else 260.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(6) {
                        com.dialbird.app.ui.theme.DialbirdShimmerBox(Modifier.fillMaxWidth().height(128.dp), cornerRadius = 10.dp)
                    }
                }
            } else PlexInfoCard(
                title = stringResource(
                    when {
                        state.scoresStale -> R.string.sports_scores_unavailable_title
                        !state.hasLoadedScoresOnce -> R.string.sports_loading_events_title
                        else -> R.string.sports_no_events_filter_title
                    }
                ),
                body = if (state.scoresStale) {
                    listOfNotNull(stringResource(R.string.sports_espn_refresh_failed), lastUpdateSentence).joinToString(" ")
                } else stringResource(R.string.sports_switch_leagues_hint),
                actionLabel = stringResource(R.string.sports_refresh_events),
                onAction = { viewModel.refreshSportsData(force = true) },
            )
        } else {
            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Adaptive(minSize = if (isPhoneCompact) 300.dp else 260.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 28.dp),
            ) {
                itemsIndexed(events, key = { _, g -> g.gameId }) { _, g ->
                    GameScorecard(
                        modifier = restoredSportsFocus(restoreGame == g.gameId, viewModel),
                        game = g,
                        unhealthyIds = state.unhealthyChannelIds,
                        includeDateForScheduled = true,
                        activeTimeZone = activeTimeZone,
                        use24Hour = state.use24HourTime,
                        onClick = {
                            val bestIdx = selectHealthyFeedIndex(g.feeds, state.unhealthyChannelIds)
                            val topFeed = g.feeds.getOrNull(bestIdx)
                            val allOffline = g.feeds.isNotEmpty() && g.feeds.all { it.channelId in state.unhealthyChannelIds }
                            val actionKind = GameScorecardPolicy.resolvePrimaryActionKind(g, topFeed, allOffline)
                            when {
                                actionKind == PrimaryActionKind.WATCH_REPLAY -> viewModel.openGameReplayIfAvailable(g)
                                g.feeds.size > 1 -> broadcastPickerGame = g
                                actionKind != PrimaryActionKind.NONE && g.feeds.isNotEmpty() -> viewModel.openGameInSinglePlayer(g, bestIdx)
                                else -> viewModel.showToast(noChannelMatchedToast)
                            }
                        },
                    )
                }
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
            onDismiss = { broadcastPickerGame = null },
        )
    }
}

@Composable
private fun GameReplaysTab(
    catchup: List<GameEventItem>,
    state: MainUiState,
    viewModel: MainViewModel,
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
        catchupGames.none { "cu_${it.gameId}" == restoreReplay } && filteredVod.none { it.replayId == restoreReplay }
    LaunchedEffect(restoreReplay, continueWatchingReplays.size, catchupGames, filteredVod) {
        if (restoreReplay == null) return@LaunchedEffect
        val cwOffset = if (continueWatchingReplays.isNotEmpty()) 2 else 0
        val cuIndex = catchupGames.indexOfFirst { "cu_${it.gameId}" == restoreReplay }
        val vodIndex = filteredVod.indexOfFirst { it.replayId == restoreReplay }
        if (cuIndex >= 0) replayListState.scrollToItem(cwOffset + 1 + cuIndex)
        else if (vodIndex >= 0) replayListState.scrollToItem(cwOffset + (if (catchupGames.isEmpty()) 0 else 1 + catchupGames.size) + 1 + vodIndex)
    }
    val voiceSearchReplaysDesc = stringResource(R.string.a11y_voice_search_replays)
    val voiceSearchReplaysPrompt = stringResource(R.string.sports_voice_search_replays_prompt)
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ClubhouseTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text(stringResource(R.string.sports_search_replays), color = PlexTextMuted, fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier.weight(1f).then(restoredSportsFocus(replayMissing, viewModel)),
            )
            if (isVoiceAvailable && launchVoice != null) {
                PlexActionPill(
                    label = stringResource(R.string.common_voice),
                    accentTint = PlexGold,
                    modifier = Modifier.semantics { contentDescription = voiceSearchReplaysDesc },
                    onClick = { launchVoice(voiceSearchReplaysPrompt) { spoken -> query = spoken } },
                )
            }
            if (query.isNotBlank()) {
                PlexActionPill(stringResource(R.string.common_clear)) { query = "" }
            }
        }

        if (continueWatchingReplays.isEmpty() && catchupGames.isEmpty() && filteredVod.isEmpty()) {
            PlexInfoCard(
                title = stringResource(if (query.isBlank()) R.string.sports_no_replays_title else R.string.sports_no_matching_replays_title),
                body = stringResource(if (query.isBlank()) R.string.sports_no_replays_body else R.string.sports_no_matching_replays_body),
                actionLabel = stringResource(if (query.isBlank()) R.string.sports_manage_sources else R.string.sports_clear_search),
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
                item(key = "cw_header") {
                    Text(stringResource(R.string.sports_continue_watching), color = PlexGold, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
                item(key = "cw_row") {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(continueWatchingReplays, key = { "cw_${it.itemKey}" }) { item ->
                            val frac = if (item.durationMs > 0L) {
                                (item.positionMs.toFloat() / item.durationMs.toFloat()).coerceIn(0f, 1f)
                            } else 0f
                            val isCatchup = item.itemType.equals("catchup", ignoreCase = true)
                            PlexDoubleRingCard(
                                modifier = Modifier.width(248.dp),
                                onClick = { viewModel.openContinueWatchingItem(item) },
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = item.title,
                                        color = PlexWhite,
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
                                        PlexMetadataTag(
                                            text = stringResource(if (isCatchup) R.string.common_catchup else R.string.common_replay),
                                            tint = if (isCatchup) PlexLiveGreen else PlexGold,
                                        )
                                        val timeLabel = if (item.durationMs > 0L) {
                                            "${LocaleFormatters.formatDuration(item.positionMs, isRtl)} / ${LocaleFormatters.formatDuration(item.durationMs, isRtl)}"
                                        } else {
                                            LocaleFormatters.formatDuration(item.positionMs, isRtl)
                                        }
                                        Text(
                                            text = timeLabel,
                                            color = PlexTextMuted,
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
                                                    .clip(RoundedCornerShape(2.dp))
                                                    .background(PlexCardDivider),
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxWidth(frac)
                                                        .fillMaxHeight()
                                                        .background(com.dialbird.app.ui.theme.PlexAccentText),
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
                item {
                    Text(stringResource(R.string.sports_catchup_game_replays), color = PlexGold, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
                items(catchupGames, key = { "cu_${it.gameId}" }) { g ->
                    PlexDoubleRingCard(modifier = restoredSportsFocus(restoreReplay == "cu_${g.gameId}", viewModel), onClick = { replayTarget = "cu_${g.gameId}"; viewModel.openGameReplayIfAvailable(g) }) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                                Text(g.title, color = PlexWhite, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val leagueLabel = DialbirdStringMappers.localizedLeagueLabel(g.league, g.leagueLabel)
                                Text(
                                    text = "$leagueLabel · ${g.catchupProgram?.title.orEmpty()}",
                                    color = PlexTextMuted,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            PlexMetadataTag(stringResource(R.string.common_catchup), PlexLiveGreen)
                        }
                    }
                }
            }
            if (filteredVod.isNotEmpty()) {
                item {
                    Text(stringResource(R.string.sports_provider_replay_archive, filteredVod.size), color = PlexGold, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
                items(filteredVod, key = { it.replayId }) { rep: SportsReplayEntity ->
                    val progress = state.progressByKey[PlaybackProgressEntity.buildKey("replay", rep.replayId)]
                    PlexDoubleRingCard(modifier = restoredSportsFocus(restoreReplay == rep.replayId, viewModel), onClick = { replayTarget = rep.replayId; viewModel.openSportsReplay(rep) }) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(rep.title, color = PlexWhite, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(rep.categoryName, color = PlexTextMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (progress != null && progress.durationMs > 0L && progress.positionMs >= 5_000L) {
                                    val frac = (progress.positionMs.toFloat() / progress.durationMs.toFloat()).coerceIn(0f, 1f)
                                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth(0.6f)
                                                .height(3.dp)
                                                .clip(RoundedCornerShape(2.dp))
                                                .background(PlexCardDivider),
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth(frac)
                                                    .fillMaxHeight()
                                                    .background(com.dialbird.app.ui.theme.PlexAccentText),
                                            )
                                        }
                                    }
                                }
                            }
                            PlexMetadataTag(rep.containerExt.uppercase(), PlexGold)
                        }
                    }
                }
            }
        }
    }
}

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
    onClick: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val bestIdx = selectHealthyFeedIndex(game.feeds, unhealthyIds)
    val topFeed = game.feeds.getOrNull(bestIdx)
    val allOffline = game.feeds.isNotEmpty() && game.feeds.all { it.channelId in unhealthyIds }
    val statusCategory = GameScorecardPolicy.classifyGameStatus(game)
    val statusText = DialbirdStringMappers.localizedGameTopStatus(game, includeDateForScheduled, activeTimeZone, use24Hour, activeLocale)
    val networkText = GameScorecardPolicy.formatPrimaryNetwork(game, topFeed)
    val awayName = GameScorecardPolicy.formatTeamDisplayName(game.awayTeam)
    val homeName = GameScorecardPolicy.formatTeamDisplayName(game.homeTeam)
    val awayScore = GameScorecardPolicy.formatTeamScore(game, isHome = false)
    val homeScore = GameScorecardPolicy.formatTeamScore(game, isHome = true)
    val actionKind = GameScorecardPolicy.resolvePrimaryActionKind(game, topFeed, allOffline)
    val actionLabel = primaryActionDisplayLabel(actionKind)

    PlexDoubleRingCard(
        modifier = modifier.heightIn(min = 128.dp),
        onFocused = onFocused,
        onClick = onClick,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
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
                    PlexMetadataTag(
                        text = statusText,
                        tint = when (statusCategory) {
                            GameStatusCategory.LIVE -> PlexLiveGreen
                            GameStatusCategory.POSTPONED, GameStatusCategory.CANCELED -> PlexRose
                            else -> PlexTextMuted
                        },
                    )
                    if (!sportDisambiguationLabel.isNullOrBlank()) {
                        PlexMetadataTag(text = DialbirdStringMappers.localizedSportDisambiguationLabel(sportDisambiguationLabel), tint = PlexGold)
                    } else if (matchedTeamNames.size >= 2) {
                        val vsTag = if (matchedTeamNames.size == 2) {
                            stringResource(R.string.sports_vs_joiner, matchedTeamNames[0], matchedTeamNames[1])
                        } else {
                            matchedTeamNames.joinToString(" · ")
                        }
                        PlexMetadataTag(text = vsTag, tint = PlexGold)
                    }
                }
                if (networkText.isNotBlank()) {
                    Text(
                        text = networkText,
                        color = PlexGold,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (homeName.isBlank() && awayName.isBlank()) {
                    Text(game.title, color = PlexWhite, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                } else {
                    ScorecardTeamRow(awayName, awayScore, game.isLive)
                    ScorecardTeamRow(homeName, homeScore, game.isLive)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = actionLabel,
                    color = when (actionKind) {
                        PrimaryActionKind.WATCH_LIVE -> PlexLiveGreen
                        PrimaryActionKind.TUNE_PREGAME,
                        PrimaryActionKind.WATCH_REPLAY,
                        PrimaryActionKind.VIEW_BROADCASTS -> PlexGold
                        else -> PlexTextSubtle
                    },
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
                val detail = when {
                    allOffline -> stringResource(R.string.sports_feed_offline)
                    topFeed != null -> {
                        val cand = topFeed.callSign.ifBlank { topFeed.network.ifBlank { topFeed.title } }.trim()
                        if (cand.equals(networkText, ignoreCase = true)) "" else cand
                    }
                    else -> ""
                }
                if (detail.isNotBlank()) {
                    Text(
                        text = detail,
                        color = PlexTextMuted,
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
private fun ScorecardTeamRow(teamName: String, score: String, isLive: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = teamName,
            color = PlexWhite,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        Text(
            text = score,
            color = if (isLive) PlexLiveGreen else PlexWhite,
            style = com.dialbird.app.ui.theme.TabularTextStyle,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.End,
            maxLines = 1,
            modifier = Modifier.width(44.dp),
        )
    }
}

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
    onDismiss: () -> Unit,
) {
    val activeFocusRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val safeActive = activeIndex.coerceIn(0, (feeds.size - 1).coerceAtLeast(0))
    val targetIdx = if (isInPlayer) safeActive else recommendedIndex.coerceIn(0, (feeds.size - 1).coerceAtLeast(0))

    AdaptiveDialog(onDismissRequest = onDismiss, maxWidth = 560.dp) {
        androidx.compose.runtime.CompositionLocalProvider(
            com.dialbird.app.ui.theme.LocalVideoOverlaySurface provides false,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(PlexCardSurface)
                    .border(1.dp, PlexBorderSubtle, RoundedCornerShape(12.dp))
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.sports_choose_broadcast), color = PlexWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        Text(title, color = PlexTextMuted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    PlexActionPill(label = stringResource(R.string.common_close), focusRequester = activeFocusRequester.takeIf { feeds.isEmpty() }, onClick = onDismiss)
                    if (feeds.isEmpty()) LaunchedEffect(Unit) { activeFocusRequester.requestFocus() }
                }

                LaunchedEffect(targetIdx, feeds.size) {
                    if (feeds.isNotEmpty()) listState.scrollToItem(targetIdx)
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(feeds, key = { idx, f -> "${f.channelId}_$idx" }) { idx, feed ->
                        if (idx == targetIdx) LaunchedEffect(activeFocusRequester) { activeFocusRequester.requestFocus() }
                        val isCurrent = isInPlayer && idx == safeActive
                        val isOffline = feed.channelId in unhealthyIds
                        val isRec = !isOffline && idx == recommendedIndex
                        PlexDoubleRingCard(
                            modifier = Modifier.fillMaxWidth().let {
                                if (idx == targetIdx) it.focusRequester(activeFocusRequester) else it
                            },
                            onClick = {
                                if (isOffline && !isCurrent) onOfflineSelected() else onSelectFeed(idx)
                            },
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                        if (isOffline) PlexMetadataTag(stringResource(R.string.common_offline), PlexRose)
                                        if (isCurrent) PlexMetadataTag(stringResource(R.string.sports_active_check), PlexLiveGreen)
                                        else if (isRec) PlexMetadataTag(stringResource(R.string.sports_recommended_badge), com.dialbird.app.ui.theme.PlexAccentText)
                                        PlexMetadataTag(DialbirdStringMappers.localizedFeedBadgeLabel(feed), confidenceColor(feed.carriageConfidence))
                                        PlexMetadataTag(ChannelDirectoryPolicy.formatQualityBadge(feed.heightPx, feed.fpsTier), PlexTextMuted)
                                    }
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(feed.title, color = PlexWhite, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Text(
                                    text = stringResource(
                                        when {
                                            isCurrent -> R.string.common_active_title
                                            isOffline -> R.string.common_offline_title
                                            isRec -> R.string.sports_recommended_title
                                            else -> R.string.common_watch
                                        }
                                    ),
                                    color = if (isCurrent) PlexLiveGreen else PlexTextMuted,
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
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun TeamScheduleDialog(
    team: MyTeamCard,
    unhealthyIds: Set<String>,
    reminders: List<ReminderEntity>,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    isPhoneCompact: Boolean,
    onSelectGame: (GameEventItem, Int) -> Unit,
    onOpenReplay: (GameEventItem) -> Unit,
    onChooseBroadcast: (GameEventItem) -> Unit,
    onToggleReminder: (GameEventItem, String, ReminderEntity?) -> Unit,
    onDismiss: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val games = remember(team) { MyTeamsSchedulePolicy.collectTeamUpcomingGames(team) }
    AdaptiveDialog(onDismissRequest = onDismiss, maxWidth = 620.dp) {
        Column(
            modifier = Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(PlexCardSurface)
                .border(1.dp, PlexCardDivider, RoundedCornerShape(12.dp))
                .padding(if (isPhoneCompact) 14.dp else 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    LocalVectorBadge(team.badgeCode, team.primaryColor, team.accentColor, 40.dp)
                    Column {
                        Text(team.displayName, color = PlexWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        Text(pluralStringResource(R.plurals.sports_team_games_count, games.size, games.size), color = PlexTextMuted, fontSize = 12.sp)
                    }
                }
                PlexActionPill(label = stringResource(R.string.common_close), onClick = onDismiss)
            }
            if (games.isEmpty()) {
                Text(stringResource(R.string.sports_no_upcoming_for_team, team.displayName), color = PlexTextMuted, fontSize = 14.sp)
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(games, key = { it.gameId }) { g ->
                        val bestIdx = selectHealthyFeedIndex(g.feeds, unhealthyIds)
                        val topFeed = g.feeds.getOrNull(bestIdx)
                        val allOffline = g.feeds.isNotEmpty() && g.feeds.all { it.channelId in unhealthyIds }
                        val statusCategory = GameScorecardPolicy.classifyGameStatus(g)
                        val actionKind = GameScorecardPolicy.resolvePrimaryActionKind(g, topFeed, allOffline)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(PlexObsidian)
                                .border(1.dp, PlexCardDivider, RoundedCornerShape(8.dp))
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                PlexMetadataTag(
                                    DialbirdStringMappers.localizedGameTopStatus(g, true, activeTimeZone, use24Hour, activeLocale),
                                    when (statusCategory) {
                                        GameStatusCategory.LIVE -> PlexLiveGreen
                                        GameStatusCategory.POSTPONED, GameStatusCategory.CANCELED -> PlexRose
                                        else -> PlexGold
                                    },
                                )
                                val net = GameScorecardPolicy.formatPrimaryNetwork(g, topFeed)
                                if (net.isNotBlank()) PlexMetadataTag(net, PlexTextMuted)
                            }
                            Text(
                                text = "${GameScorecardPolicy.formatTeamDisplayName(g.awayTeam)} @ ${GameScorecardPolicy.formatTeamDisplayName(g.homeTeam)}",
                                color = PlexWhite,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                when {
                                    actionKind == PrimaryActionKind.WATCH_REPLAY -> {
                                        PlexActionPill(primaryActionDisplayLabel(actionKind), selected = true, accentTint = PlexGold) { onOpenReplay(g) }
                                    }
                                    actionKind != PrimaryActionKind.NONE && g.feeds.isNotEmpty() && !allOffline -> {
                                        PlexActionPill(
                                            label = primaryActionDisplayLabel(actionKind),
                                            selected = true,
                                            accentTint = if (actionKind == PrimaryActionKind.WATCH_LIVE) PlexLiveGreen else PlexGold,
                                        ) { onSelectGame(g, bestIdx) }
                                        if (g.feeds.size > 1) {
                                            PlexActionPill(stringResource(R.string.sports_action_broadcasts_count, g.feeds.size)) { onChooseBroadcast(g) }
                                        }
                                    }
                                    else -> {
                                        PlexMetadataTag(primaryActionDisplayLabel(PrimaryActionKind.NONE), PlexTextMuted)
                                    }
                                }
                                val nowSec = System.currentTimeMillis() / 1000L
                                if (!g.isLive && !g.isCompleted && g.startTs > nowSec) {
                                    val rem = reminders.firstOrNull { it.gameId == g.gameId }
                                    PlexActionPill(
                                        label = stringResource(if (rem != null) R.string.sports_reminder_short_check else R.string.sports_remind_me),
                                        selected = rem != null,
                                        accentTint = PlexGold,
                                    ) { onToggleReminder(g, topFeed?.channelId.orEmpty(), rem) }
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
private fun restoredSportsFocus(restore: Boolean, viewModel: MainViewModel): Modifier {
    if (!restore) return Modifier
    val requester = remember { FocusRequester() }
    LaunchedEffect(requester) {
        requester.requestFocus()
        viewModel.consumePendingContentFocusRestore()
    }
    return Modifier.focusRequester(requester)
}
