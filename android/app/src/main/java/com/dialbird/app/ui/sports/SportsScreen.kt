package com.dialbird.app.ui.sports

import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.ui.semantics.heading
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.LocalMinuteClockEpoch
import com.dialbird.app.ui.theme.PlexAccentText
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
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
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
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.PlexActionPill
import com.dialbird.app.ui.theme.PlexBorderSubtle
import com.dialbird.app.ui.theme.PlexCardDivider
import com.dialbird.app.ui.theme.PlexCardSurface
import com.dialbird.app.ui.theme.PlexCardSurfaceFocused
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
import com.dialbird.app.ui.theme.rememberEpgNowBucketSecState
import kotlinx.coroutines.delay
import java.util.TimeZone

private val SportsSubTabShape = RoundedCornerShape(8.dp)
private val SportsIndicatorShape = RoundedCornerShape(1.5.dp)
private val SportsProgressShape = RoundedCornerShape(2.dp)
private val SportsLeagueBarShape = RoundedCornerShape(10.dp)
private val SportsSpotlightShape = RoundedCornerShape(12.dp)
private val SportsTeamDialogCardShape = RoundedCornerShape(10.dp)
private val SPORTS_CFB_FILTERS = listOf(
    "top25" to R.string.sports_cfb_top25,
    "sec" to R.string.sports_cfb_sec,
    "live" to R.string.sports_cfb_live,
    "all" to R.string.sports_cfb_all,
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
    viewModel: MainViewModel,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    isPhoneCompact: Boolean = false,
) {
    val nowSecState = rememberEpgNowBucketSecState()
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
    val catchup by remember(providerEvents, state.myTeams, state.games, availableChannels, state.parent, nowSecState) {
        androidx.compose.runtime.derivedStateOf {
            if (state.parent.restricted && state.parent.lockReplays) {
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
                                active = tab == activeTab,
                                onSelect = { viewModel.selectSportsSubTab(tab) },
                            )
                        }
                    }
                }
                PlexActionPill(stringResource(R.string.common_refresh)) { viewModel.refreshSportsData(force = true) }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(PlexCardDivider))
        }

        when (activeTab) {
            SportsSubTab.MY_TEAMS -> MyTeamsTab(
                state = state,
                viewModel = viewModel,
                activeTimeZone = activeTimeZone,
                isPhoneCompact = isPhoneCompact,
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MyTeamsTab(
    state: MainUiState,
    viewModel: MainViewModel,
    activeTimeZone: TimeZone,
    isPhoneCompact: Boolean,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val tomorrowLabel = stringResource(R.string.common_tomorrow)
    val noMatchingBroadcastToast = stringResource(R.string.sports_no_matching_broadcast_toast)
    val feedOfflineToast = stringResource(R.string.sports_feed_offline_toast)
    val nowSec = LocalMinuteClockEpoch.current / 1000L
    val focusRestore = rememberTvFocusRestoreScope()
    val fallbackFocus = remember { FocusRequester() }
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
                        stringResource(R.string.sports_games_today),
                        color = PlexWhite,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (schedule.gamesToday.isNotEmpty()) {
                        val liveCount = remember(schedule.gamesToday) { schedule.gamesToday.count { it.game.isLive } }
                        PlexMetadataTag(
                            text = if (liveCount > 0) {
                                stringResource(R.string.sports_today_live_count, liveCount, schedule.gamesToday.size)
                            } else {
                                stringResource(R.string.sports_today_count, schedule.gamesToday.size)
                            },
                            tint = if (liveCount > 0) PlexLiveGreen else PlexAccentText,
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
                        items(schedule.gamesToday, key = { "today_${it.game.gameId}" }, contentType = { "sports_scorecard" }) { item ->
                            val cardFocus = remember(item.game.gameId) { FocusRequester() }
                            val matchedNames = remember(item.matchedTeams) { item.matchedTeams.map { it.shortName } }
                            GameScorecard(
                                game = item.game,
                                unhealthyIds = state.unhealthyChannelIds,
                                includeDateForScheduled = false,
                                sportDisambiguationLabel = item.sportDisambiguationLabel,
                                matchedTeamNames = matchedNames,
                                activeTimeZone = activeTimeZone,
                                use24Hour = state.use24HourTime,
                                modifier = Modifier.width(if (isPhoneCompact) 280.dp else 320.dp)
                                    .focusRequester(cardFocus)
                                    .then(restoredSportsFocus(restoreTeamTarget == item.game.gameId, viewModel)),
                                onFocused = {
                                    focusRestore.record(cardFocus)
                                    spotlightState.focusedGameId = item.game.gameId
                                    item.matchedTeams.firstOrNull()?.let { spotlightState.focusedTeamKey = it.key }
                                },
                                onLongClick = {
                                    focusRestore.record(cardFocus)
                                    val g = item.game
                                    lastTeamTarget = g.gameId
                                    when {
                                        g.feeds.size > 1 -> broadcastPickerGame = g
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
                                        g.isCompleted -> viewModel.openGameReplayIfAvailable(g, item.matchedTeams.firstOrNull()?.key)
                                    }
                                },
                                onClick = {
                                    focusRestore.record(cardFocus)
                                    val g = item.game
                                    lastTeamTarget = g.gameId
                                    val bestIdx = selectHealthyFeedIndex(g.feeds, state.unhealthyChannelIds)
                                    val topFeed = g.feeds.getOrNull(bestIdx)
                                    val allOffline = g.feeds.isNotEmpty() && g.feeds.all { it.channelId in state.unhealthyChannelIds }
                                    val actionKind = GameScorecardPolicy.resolvePrimaryActionKind(g, topFeed, allOffline)
                                    // UI-P1-18: Unify card click behavior with Event Guide (open BroadcastPickerDialog when feeds.size > 1).
                                    when {
                                        actionKind == PrimaryActionKind.WATCH_REPLAY -> viewModel.openGameReplayIfAvailable(g, item.matchedTeams.firstOrNull()?.key)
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
                    color = PlexWhite,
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
                        val cardFocus = remember("${dayGroup.dayKey}_${item.game.gameId}") { FocusRequester() }
                        val matchedNames = remember(item.matchedTeams) { item.matchedTeams.map { it.shortName } }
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
                            matchedTeamNames = matchedNames,
                            activeTimeZone = activeTimeZone,
                            use24Hour = state.use24HourTime,
                            modifier = Modifier.width(if (isPhoneCompact) 280.dp else 320.dp)
                                .focusRequester(cardFocus)
                                .then(restoredSportsFocus(restoreTeamTarget == item.game.gameId, viewModel)),
                            onFocused = {
                                focusRestore.record(cardFocus)
                                spotlightState.focusedGameId = item.game.gameId
                                item.matchedTeams.firstOrNull()?.let { spotlightState.focusedTeamKey = it.key }
                            },
                            onLongClick = {
                                focusRestore.record(cardFocus)
                                val g = item.game
                                lastTeamTarget = g.gameId
                                when {
                                    g.feeds.size > 1 -> broadcastPickerGame = g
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
                                val g = item.game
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
                    stringResource(R.string.sports_all_my_teams),
                    color = PlexWhite,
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
                        PlexDoubleRingCard(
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
    spotlightState: MyTeamsSpotlightState,
    myTeams: List<MyTeamCard>,
    allScheduledGames: List<com.dialbird.app.sports.ScheduledMyTeamGame>,
    nowSec: Long,
    unhealthyIds: Set<String>,
    reminders: List<ReminderEntity>,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    isPhoneCompact: Boolean,
    onOpenGame: (GameEventItem, Int, String?) -> Unit,
    onOpenReplay: (GameEventItem, String?) -> Unit,
    onChooseBroadcast: (GameEventItem) -> Unit,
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
    val focusedGame = remember(allScheduledGames, focusedGameId, activeTeam, nowSec / 60L) {
        allScheduledGames.firstOrNull { it.game.gameId == focusedGameId }?.game
            ?: activeTeam?.let { MyTeamsSchedulePolicy.collectTeamUpcomingGames(it, nowSec).firstOrNull() }
    }
    val defaultAccent = PlexGold
    val primaryColor = remember(activeTeam?.primaryColor) { parseHexColor(activeTeam?.primaryColor) ?: Color(0xFF1F2937) }
    val accentColor = remember(activeTeam?.accentColor, defaultAccent) { parseHexColor(activeTeam?.accentColor) ?: defaultAccent }
    val bestIdx = remember(focusedGame, unhealthyIds) { focusedGame?.let { selectHealthyFeedIndex(it.feeds, unhealthyIds) } ?: 0 }
    val topFeed = focusedGame?.feeds?.getOrNull(bestIdx)
    val allOffline = focusedGame != null && focusedGame.feeds.isNotEmpty() && focusedGame.feeds.all { it.channelId in unhealthyIds }
    val actionKind = focusedGame?.let { GameScorecardPolicy.resolvePrimaryActionKind(it, topFeed, allOffline) } ?: PrimaryActionKind.NONE
    val statusCategory = focusedGame?.let(GameScorecardPolicy::classifyGameStatus)
    val cardBg = PlexCardSurface
    val bannerBrush = remember(primaryColor, cardBg, isRtl) {
        val stops = if (isRtl) {
            listOf(cardBg, primaryColor.copy(alpha = 0.16f))
        } else {
            listOf(primaryColor.copy(alpha = 0.16f), cardBg)
        }
        Brush.horizontalGradient(colors = stops)
    }
    val borderColor = if (palette.isDark) accentColor.copy(alpha = 0.48f) else PlexBorderSubtle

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
                            PlexMetadataTag(
                                text = stat,
                                tint = when (statusCategory) {
                                    GameStatusCategory.LIVE -> PlexLiveGreen
                                    GameStatusCategory.POSTPONED, GameStatusCategory.CANCELED -> PlexRose
                                    else -> PlexAccentText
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
                                    color = if (focusedGame.isLive) PlexLiveGreen else PlexWhite,
                                    style = TabularTextStyle,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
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
                        val feedName = topFeed?.title?.takeIf { it.isNotBlank() && !it.equals(net, ignoreCase = true) }
                        val sub = listOfNotNull(net.takeIf { it.isNotBlank() }, feedName).joinToString(" · ")
                        if (sub.isNotBlank()) {
                            Text(
                                text = sub,
                                color = PlexTextMuted,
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
                        PrimaryActionKind.WATCH_REPLAY -> {
                            PlexActionPill(
                                label = stringResource(R.string.sports_action_watch_replay_title),
                                selected = true,
                                accentTint = PlexGold,
                                onClick = { onOpenReplay(focusedGame, activeTeam?.key) },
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
                                    onClick = { onOpenGame(focusedGame, bestIdx, activeTeam?.key) },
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
    PlexActionPill(
        label = stringResource(if (existingRem != null) R.string.sports_reminder_set_check else R.string.guide_set_reminder),
        selected = existingRem != null,
        accentTint = PlexGold,
        onClick = { onToggleReminder(focusedGame, chId, existingRem) },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GameHubTab(
    providerEvents: List<GameEventItem>,
    state: MainUiState,
    viewModel: MainViewModel,
    activeTimeZone: TimeZone,
    isPhoneCompact: Boolean,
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
                .fillMaxWidth()
                .selectableGroup()
                .clip(SportsLeagueBarShape)
                .background(PlexDrawerBlack)
                .border(1.dp, PlexCardDivider, SportsLeagueBarShape),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            item(key = "lg_all", contentType = "league_chip") {
                PlexActionPill(
                    label = stringResource(R.string.sports_all_events),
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
                            .background(PlexCardDivider),
                    )
                }
            }
            items(visibleLeagues, key = { it.key }, contentType = { "league_chip" }) { lg ->
                PlexActionPill(
                    label = DialbirdStringMappers.localizedLeagueLabel(lg.key, lg.label),
                    selected = state.selectedLeague == lg.key,
                    selectable = true,
                    accentTint = PlexGold,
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
                    PlexActionPill(
                        label = stringResource(labelRes),
                        selected = state.selectedSubfilter == k,
                        selectable = true,
                        accentTint = PlexGold,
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
                    items(6, key = { "shimmer_$it" }, contentType = { "shimmer" }) {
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
                                    g.feeds.size > 1 -> broadcastPickerGame = g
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
                                    g.isCompleted -> viewModel.openGameReplayIfAvailable(g)
                                }
                            },
                            onClick = {
                                focusRestore.record(cardFocus)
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
                label = { Text(stringResource(R.string.sports_search_replays)) },
                singleLine = true,
                modifier = Modifier.weight(1f).then(restoredSportsFocus(replayMissing, viewModel)),
            )
            if (isVoiceAvailable && launchVoice != null) {
                PlexActionPill(
                    label = stringResource(R.string.common_voice),
                    accentTint = PlexGold,
                    contentDescription = voiceSearchReplaysDesc,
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
                item(key = "cw_header", contentType = "replays_header") {
                    Text(
                        stringResource(R.string.sports_continue_watching),
                        color = PlexAccentText,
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
                            PlexDoubleRingCard(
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
                                            tint = if (isCatchup) PlexLiveGreen else PlexAccentText,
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
                                                    .clip(SportsProgressShape)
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
                item(key = "cu_header") {
                    Text(
                        stringResource(R.string.sports_catchup_game_replays),
                        color = PlexAccentText,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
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
                item(key = "vod_header", contentType = "replays_header") {
                    Text(
                        stringResource(R.string.sports_provider_replay_archive, filteredVod.size),
                        color = PlexAccentText,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                items(filteredVod, key = { it.replayId }, contentType = { "vod_replay_card" }) { rep: SportsReplayEntity ->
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
                                                .clip(SportsProgressShape)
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
                            // UI-P2-07 & UI-P1-09: Clean localized replay badge with WCAG AA PlexAccentText (no raw MP4/MKV/TS).
                            PlexMetadataTag(stringResource(R.string.common_replay), PlexAccentText)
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
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val liveRailColor = PlexLiveGreen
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

    PlexDoubleRingCard(
        modifier = modifier.heightIn(min = 128.dp),
        onFocused = onFocused,
        onLongClick = onLongClick,
        longClickLabel = stringResource(R.string.sports_card_options),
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
                    PlexMetadataTag(
                        text = statusText,
                        tint = when (statusCategory) {
                            GameStatusCategory.LIVE -> PlexLiveGreen
                            GameStatusCategory.POSTPONED, GameStatusCategory.CANCELED -> PlexRose
                            else -> PlexTextMuted
                        },
                    )
                    if (!sportDisambiguationLabel.isNullOrBlank()) {
                        PlexMetadataTag(text = DialbirdStringMappers.localizedSportDisambiguationLabel(sportDisambiguationLabel), tint = PlexAccentText)
                    } else if (matchedTeamNames.size >= 2) {
                        val vsTag = if (matchedTeamNames.size == 2) {
                            stringResource(R.string.sports_vs_joiner, matchedTeamNames[0], matchedTeamNames[1])
                        } else {
                            matchedTeamNames.joinToString(" · ")
                        }
                        PlexMetadataTag(text = vsTag, tint = PlexAccentText)
                    }
                }
                if (networkText.isNotBlank()) {
                    // UI-P1-09: Use PlexAccentText instead of PlexGold directly for text (passes WCAG AA on focused dark cards).
                    Text(
                        text = networkText,
                        color = PlexAccentText,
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

            Box(Modifier.fillMaxWidth().height(1.dp).background(PlexCardDivider))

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
                        PrimaryActionKind.VIEW_BROADCASTS -> PlexAccentText
                        else -> PlexTextSubtle
                    },
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
                val detail = when {
                    allOffline -> stringResource(R.string.sports_feed_offline)
                    game.feeds.size > 1 -> stringResource(R.string.sports_action_broadcasts_count, game.feeds.size)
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
private fun ScorecardTeamRow(
    teamName: String,
    score: String,
    isLive: Boolean,
    isLeading: Boolean = false,
    isTrailingFinal: Boolean = false,
) {
    val nameColor = if (isTrailingFinal) PlexTextMuted else PlexWhite
    val nameWeight = if (isTrailingFinal) FontWeight.Medium else FontWeight.Bold
    val scoreColor = when {
        isLive && isLeading -> PlexLiveGreen
        isLive -> PlexWhite
        isTrailingFinal -> PlexTextMuted
        else -> PlexWhite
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
    onDismiss: () -> Unit,
) {
    val isTv = com.dialbird.app.ui.theme.LocalIsTvDevice.current
    val activeFocusRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val safeActive = activeIndex.coerceIn(0, (feeds.size - 1).coerceAtLeast(0))
    val targetIdx = if (isInPlayer) safeActive else recommendedIndex.coerceIn(0, (feeds.size - 1).coerceAtLeast(0))

    AdaptiveDialogScaffold(
        title = stringResource(R.string.sports_choose_broadcast),
        onDismissRequest = onDismiss,
        maxWidth = 560.dp,
        closeFocusRequester = activeFocusRequester.takeIf { feeds.isEmpty() },
        initialFocusRequester = activeFocusRequester.takeIf { feeds.isEmpty() },
        autoFocusCloseOnTv = feeds.isEmpty(),
    ) {
        Text(title, color = PlexTextMuted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)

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
                PlexDoubleRingCard(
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
                                color = if (dimmed) PlexTextMuted else PlexWhite,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                if (isOffline) PlexMetadataTag(stringResource(R.string.common_offline), PlexRose)
                                if (isCurrent) PlexMetadataTag(stringResource(R.string.sports_active_check), PlexLiveGreen)
                                else if (isRec) PlexMetadataTag(stringResource(R.string.sports_recommended_badge), PlexAccentText)
                                PlexMetadataTag(DialbirdStringMappers.localizedFeedBadgeLabel(feed), confidenceColor(feed.carriageConfidence))
                                PlexMetadataTag(ChannelDirectoryPolicy.formatQualityBadge(feed.heightPx, feed.fpsTier), PlexTextMuted)
                            }
                        }
                        if (!isCurrent && !isOffline) {
                            Text(
                                text = stringResource(R.string.common_watch),
                                color = if (isRec) PlexAccentText else PlexTextMuted,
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
    isPhoneCompact: Boolean,
    onSelectGame: (GameEventItem, Int) -> Unit,
    onOpenReplay: (GameEventItem) -> Unit,
    onChooseBroadcast: (GameEventItem) -> Unit,
    onToggleReminder: (GameEventItem, String, ReminderEntity?) -> Unit,
    onDismiss: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    // UI-P2-01: Derive team schedule & kickoff statuses from ticking LocalMinuteClockEpoch instead of stale remember(team).
    val nowSec = LocalMinuteClockEpoch.current / 1000L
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
            Text(pluralStringResource(R.plurals.sports_team_games_count, games.size, games.size), color = PlexTextMuted, fontSize = 12.sp)
        }
        if (games.isEmpty()) {
            Text(stringResource(R.string.sports_no_upcoming_for_team, team.displayName), color = PlexTextMuted, fontSize = 14.sp)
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
                            .background(PlexObsidian)
                            .border(1.dp, PlexCardDivider, SportsSubTabShape)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            PlexMetadataTag(
                                DialbirdStringMappers.localizedGameTopStatus(g, true, activeTimeZone, use24Hour, activeLocale),
                                when (statusCategory) {
                                    GameStatusCategory.LIVE -> PlexLiveGreen
                                    GameStatusCategory.POSTPONED, GameStatusCategory.CANCELED -> PlexRose
                                    else -> PlexAccentText
                                },
                            )
                            val net = GameScorecardPolicy.formatPrimaryNetwork(g, topFeed)
                            if (net.isNotBlank()) PlexMetadataTag(net, PlexTextMuted)
                        }
                        Text(
                            text = stringResource(
                                R.string.sports_matchup_at,
                                GameScorecardPolicy.formatTeamDisplayName(g.awayTeam),
                                GameScorecardPolicy.formatTeamDisplayName(g.homeTeam),
                            ),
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

@Composable
private fun SportsSubTabItem(
    tab: SportsSubTab,
    active: Boolean,
    onSelect: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val label = stringResource(tab.shortLabelRes)
    val interactionSource = remember { MutableInteractionSource() }
    val indication = LocalIndication.current
    Box(
        Modifier.defaultMinSize(minHeight = 48.dp, minWidth = 48.dp)
            .clip(SportsSubTabShape)
            .background(if (focused) PlexCardSurfaceFocused else Color.Transparent)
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
                color = if (active || focused) PlexWhite else PlexTextMuted,
                fontSize = 15.sp,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            )
            Box(
                Modifier
                    .width(32.dp)
                    .height(3.dp)
                    .clip(SportsIndicatorShape)
                    .background(if (active) PlexAccentText else Color.Transparent),
            )
        }
    }
}

@Composable
private fun restoredSportsFocus(restore: Boolean, viewModel: MainViewModel): Modifier {
    if (!restore) return Modifier
    val requester = remember { FocusRequester() }
    LaunchedEffect(requester) {
        androidx.compose.runtime.withFrameNanos { }
        runCatching { requester.requestFocus() }
        viewModel.consumePendingContentFocusRestore()
    }
    return Modifier.focusRequester(requester)
}
