package com.dialbird.app.ui.sports

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.OnboardingStepKind
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.GameScorecardPolicy
import com.dialbird.app.sports.GameStatusCategory
import com.dialbird.app.sports.MyTeamCard
import com.dialbird.app.sports.MyTeamsSchedulePolicy
import com.dialbird.app.sports.PrimaryActionKind
import com.dialbird.app.sports.ScheduledMyTeamGame
import com.dialbird.app.sports.selectHealthyFeedIndex
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.LocalVectorBadge
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.parseHexColor
import com.dialbird.app.ui.rememberPlatformNotificationPermissionRequester
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalMinuteClockEpoch
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import java.util.Locale
import java.util.TimeZone

@Stable
private class MyTeamsSpotlightState(
    initialTeamKey: String,
    initialGameId: String,
) {
    var focusedTeamKey by mutableStateOf(initialTeamKey)
    var focusedGameId by mutableStateOf(initialGameId)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MyTeamsTab(
    state: MainUiState,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone,
    isPhoneCompact: Boolean,
    onOpenBoxScore: (GameEventItem) -> Unit = {},
    onRecordFocusForBoxScore: (FocusRequester) -> Unit = {},
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val tomorrowLabel = stringResource(Res.string.common_tomorrow)
    val noMatchingBroadcastToast = stringResource(Res.string.sports_no_matching_broadcast_toast)
    val feedOfflineToast = stringResource(Res.string.sports_feed_offline_toast)
    val replaysLocked = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays
    val canMutateReminders = !state.isMutationRestricted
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
    val todayGames = remember(schedule.gamesToday) { schedule.gamesToday.distinctBy { it.game.gameId } }
    val allScheduledGames = remember(schedule, todayGames) {
        todayGames + schedule.next7Days.flatMap { it.games.distinctBy { g -> g.game.gameId } }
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
                ?: todayGames.firstOrNull()?.matchedTeams?.firstOrNull()?.key
                ?: state.myTeams.firstOrNull()?.key
                ?: ""
        }
        if (allScheduledGames.none { entry ->
                entry.game.gameId == spotlightState.focusedGameId &&
                    entry.matchedTeams.any { it.key == spotlightState.focusedTeamKey }
            }) {
            spotlightState.focusedGameId = ""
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
    val requestNotifyPermission = rememberPlatformNotificationPermissionRequester()
    val restoreGroupIndex = when {
        restoreTeamTarget == null -> -1
        restoreTeamTarget.startsWith("team_") -> 2 + schedule.next7Days.size
        todayGames.any { it.game.gameId == restoreTeamTarget } -> 1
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
                    canMutateReminders = canMutateReminders,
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
                    allowBoxScore = !state.effectiveParentRules.restricted,
                    onOpenBoxScore = onOpenBoxScore,
                    onRecordFocusForBoxScore = onRecordFocusForBoxScore,
                    onToggleReminder = { g, chId, rem ->
                        toggleSportsGameReminder(viewModel, state, g, chId, rem, requestNotifyPermission)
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
                        if (todayGames.isNotEmpty()) {
                            val liveCount = remember(todayGames) { todayGames.count { it.game.isLive } }
                            DialbirdMetadataTag(
                                text = if (liveCount > 0) {
                                    stringResource(Res.string.sports_today_live_count, liveCount, todayGames.size)
                                } else {
                                    stringResource(Res.string.sports_today_count, todayGames.size)
                                },
                                tint = if (liveCount > 0) DialbirdLiveGreen else DialbirdAccentText,
                            )
                        }
                    }
                    if (state.scoresStale) {
                        val reason = if (todayGames.isEmpty()) Res.string.sports_scores_unavailable_title else Res.string.sports_scores_stale_notice
                        Text(stringResource(reason), color = DialbirdTextMuted, fontSize = 13.sp)
                        DialbirdActionPill(stringResource(Res.string.common_retry)) { viewModel.refreshSportsData(force = true) }
                    }
                    if (todayGames.isEmpty() && !state.scoresStale) {
                        Text(
                            text = stringResource(if (!state.hasLoadedScoresOnce) Res.string.sports_loading_todays_games else Res.string.sports_no_games_today),
                            color = DialbirdTextMuted,
                            fontSize = 13.sp,
                        )
                    } else {
                        val rowState = rememberLazyListState()
                        LaunchedEffect(restoreTeamTarget, todayGames) {
                            val index = todayGames.indexOfFirst { it.game.gameId == restoreTeamTarget }
                            if (index >= 0) rowState.scrollToItem(index)
                        }
                        LazyRow(state = rowState, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            items(todayGames, key = { "today_${it.game.gameId}" }, contentType = { "sports_scorecard" }) { item ->
                                val sanitizedGame = remember(item.game, replaysLocked) { item.game.sanitizedForParental() }
                                val cardFocus = remember(sanitizedGame.gameId) { FocusRequester() }
                                val matchedNames = remember(item.matchedTeams) { item.matchedTeams.map { it.shortName } }
                                val reminder = state.reminders.firstOrNull { it.gameId == sanitizedGame.gameId }
                                val actions = resolveGameCardActions(
                                    game = sanitizedGame,
                                    unhealthyIds = state.unhealthyChannelIds,
                                    hasReminder = reminder != null,
                                    nowEpochSec = nowSec,
                                    replaysLocked = replaysLocked,
                                    canMutateReminders = canMutateReminders,
                                    hasTvMultiViewAction = sanitizedGame.hasTvMultiViewAction(state),
                                )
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
                                        onRecordFocusForBoxScore(cardFocus)
                                        spotlightState.focusedGameId = sanitizedGame.gameId
                                        item.matchedTeams.firstOrNull()?.let { spotlightState.focusedTeamKey = it.key }
                                    },
                                    longClickLabel = actions.longActionKind?.label(),
                                    onLongClick = actions.longActionKind?.let { kind ->
                                        {
                                            focusRestore.record(cardFocus)
                                            onRecordFocusForBoxScore(cardFocus)
                                            val g = sanitizedGame
                                            lastTeamTarget = g.gameId
                                            when (kind) {
                                                GameLongActionKind.OPTIONS -> broadcastPickerGame = g
                                                GameLongActionKind.SET_REMINDER, GameLongActionKind.REMOVE_REMINDER ->
                                                    toggleSportsGameReminder(viewModel, state, g, actions.topFeed?.channelId.orEmpty(), reminder, requestNotifyPermission)
                                                GameLongActionKind.WATCH_REPLAY -> viewModel.openGameReplayIfAvailable(g, item.matchedTeams.firstOrNull()?.key)
                                            }
                                        }
                                    },
                                    onClick = {
                                        focusRestore.record(cardFocus)
                                        onRecordFocusForBoxScore(cardFocus)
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
                val dayGames = remember(dayGroup.games) { dayGroup.games.distinctBy { it.game.gameId } }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        dayGroup.dayHeader,
                        color = DialbirdWhite,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                    val rowState = rememberLazyListState()
                    LaunchedEffect(restoreTeamTarget, dayGames) {
                        val index = dayGames.indexOfFirst { it.game.gameId == restoreTeamTarget }
                        if (index >= 0) rowState.scrollToItem(index)
                    }
                    LazyRow(state = rowState, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(dayGames, key = { "${dayGroup.dayKey}_${it.game.gameId}" }, contentType = { "sports_scorecard" }) { item ->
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
                            val reminder = state.reminders.firstOrNull { it.gameId == sanitizedGame.gameId }
                            val actions = resolveGameCardActions(
                                game = sanitizedGame,
                                unhealthyIds = state.unhealthyChannelIds,
                                hasReminder = reminder != null,
                                nowEpochSec = nowSec,
                                replaysLocked = replaysLocked,
                                canMutateReminders = canMutateReminders,
                                hasTvMultiViewAction = sanitizedGame.hasTvMultiViewAction(state),
                            )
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
                                    onRecordFocusForBoxScore(cardFocus)
                                    spotlightState.focusedGameId = sanitizedGame.gameId
                                    item.matchedTeams.firstOrNull()?.let { spotlightState.focusedTeamKey = it.key }
                                },
                                longClickLabel = actions.longActionKind?.label(),
                                onLongClick = actions.longActionKind?.let { kind ->
                                    {
                                        focusRestore.record(cardFocus)
                                        onRecordFocusForBoxScore(cardFocus)
                                        val g = sanitizedGame
                                        lastTeamTarget = g.gameId
                                        when (kind) {
                                            GameLongActionKind.OPTIONS -> broadcastPickerGame = g
                                            GameLongActionKind.SET_REMINDER, GameLongActionKind.REMOVE_REMINDER ->
                                                toggleSportsGameReminder(viewModel, state, g, actions.topFeed?.channelId.orEmpty(), reminder, requestNotifyPermission)
                                            GameLongActionKind.WATCH_REPLAY -> viewModel.openGameReplayIfAvailable(g, item.matchedTeams.firstOrNull()?.key)
                                        }
                                    }
                                },
                                onClick = {
                                    focusRestore.record(cardFocus)
                                    onRecordFocusForBoxScore(cardFocus)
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
                val uniqueTeams = remember(state.myTeams) { state.myTeams.distinctBy { it.key } }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(Res.string.sports_all_my_teams),
                        color = DialbirdWhite,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                    val rowState = rememberLazyListState()
                    LaunchedEffect(restoreTeamTarget, uniqueTeams) {
                        val index = uniqueTeams.indexOfFirst { "team_${it.key}" == restoreTeamTarget }
                        if (index >= 0) rowState.scrollToItem(index)
                    }
                    LazyRow(state = rowState, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        itemsIndexed(uniqueTeams, key = { _, it -> "team_${it.key}" }, contentType = { _, _ -> "sports_team_card" }) { idx, team ->
                            val teamFocus = remember(team.key) { FocusRequester() }
                            val nextOrLive = team.liveGame ?: team.nextGame
                            DialbirdDoubleRingCard(
                                modifier = Modifier.width(210.dp)
                                    .focusRequester(if (idx == 0) fallbackFocus else teamFocus)
                                    .then(restoredSportsFocus(restoreTeamTarget == "team_${team.key}", viewModel)),
                                onFocused = {
                                    focusRestore.record(if (idx == 0) fallbackFocus else teamFocus)
                                    onRecordFocusForBoxScore(if (idx == 0) fallbackFocus else teamFocus)
                                    spotlightState.focusedTeamKey = team.key
                                    spotlightState.focusedGameId = ""
                                },
                                onClick = {
                                    focusRestore.record(if (idx == 0) fallbackFocus else teamFocus)
                                    onRecordFocusForBoxScore(if (idx == 0) fallbackFocus else teamFocus)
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
            isRefreshing = state.sportsRefreshing,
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
            onOpenBoxScore = if (!state.effectiveParentRules.restricted && (g.isLive || g.isCompleted) && g.league.isNotBlank() && (g.espnEventId.isNotBlank() || g.gameId.isNotBlank())) ({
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
            canMutateReminders = canMutateReminders,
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
                toggleSportsGameReminder(viewModel, state, g, chId, rem, requestNotifyPermission)
            },
            onDismiss = { scheduleDialogTeam = null },
        )
    }
}

@Composable
private fun MyTeamsSpotlightBanner(
    spotlightState: MyTeamsSpotlightState,
    myTeams: List<MyTeamCard>,
    allScheduledGames: List<ScheduledMyTeamGame>,
    nowSec: Long,
    unhealthyIds: Set<String>,
    reminders: List<ReminderEntity>,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    isPhoneCompact: Boolean,
    replaysLocked: Boolean = false,
    canMutateReminders: Boolean = true,
    allowBoxScore: Boolean,
    onOpenGame: (GameEventItem, Int, String?) -> Unit,
    onOpenReplay: (GameEventItem, String?) -> Unit,
    onChooseBroadcast: (GameEventItem) -> Unit,
    onOpenBoxScore: (GameEventItem) -> Unit = {},
    onRecordFocusForBoxScore: (FocusRequester) -> Unit = {},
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
        val raw = allScheduledGames.firstOrNull { entry ->
            entry.game.gameId == focusedGameId && entry.matchedTeams.any { it.key == activeTeam?.key }
        }?.game ?: activeTeam?.let { MyTeamsSchedulePolicy.collectTeamUpcomingGames(it, nowSec).firstOrNull() }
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
    val boxScoreBtnFocus = remember { FocusRequester() }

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
                                    // UI-PB-P2-6: Preserve LTR team-scoreline direction in RTL locales via bidiWrap.
                                    text = LocaleFormatters.bidiWrap("$awayCode $awayScore – $homeScore $homeCode".trim(), isRtl),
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
                    if (allowBoxScore && (focusedGame.isLive || focusedGame.isCompleted) &&
                        focusedGame.league.isNotBlank() &&
                        (focusedGame.espnEventId.isNotBlank() || focusedGame.gameId.isNotBlank())
                    ) {
                        DialbirdActionPill(
                            label = stringResource(Res.string.sports_box_score_button),
                            accentTint = DialbirdAccentText,
                            focusRequester = boxScoreBtnFocus,
                            onClick = {
                                onRecordFocusForBoxScore(boxScoreBtnFocus)
                                onOpenBoxScore(focusedGame)
                            },
                        )
                    }
                    if (canMutateReminders) {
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

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun TeamScheduleDialog(
    team: MyTeamCard,
    unhealthyIds: Set<String>,
    reminders: List<ReminderEntity>,
    activeTimeZone: TimeZone,
    use24Hour: Boolean,
    replaysLocked: Boolean = false,
    canMutateReminders: Boolean = true,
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
    val games = remember(team, nowSec / 60L) {
        MyTeamsSchedulePolicy.collectTeamUpcomingGames(team, nowSec).distinctBy { it.gameId }
    }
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
                            if (canMutateReminders && !g.isLive && !g.isCompleted && g.startTs > nowSec) {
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
