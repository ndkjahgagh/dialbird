package com.dialbird.app.ui.sports

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.OnboardingStepKind
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.sports.GameScorecardPolicy
import com.dialbird.app.sports.GameStatusCategory
import com.dialbird.app.sports.PrimaryActionKind
import com.dialbird.app.sports.selectHealthyFeedIndex
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.desktopTvDpadFocusFallback
import com.dialbird.app.ui.rememberPlatformNotificationPermissionRequester
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdShimmerBox
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.LocalMinuteClockEpoch
import com.dialbird.app.ui.theme.ProvideSharedShimmerPhase
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

private val SPORTS_CFB_FILTERS = listOf(
    "top25" to Res.string.sports_cfb_top25,
    "sec" to Res.string.sports_cfb_sec,
    "live" to Res.string.sports_cfb_live,
    "all" to Res.string.sports_cfb_all,
)

internal enum class GameLongActionKind {
    OPTIONS,
    SET_REMINDER,
    REMOVE_REMINDER,
    WATCH_REPLAY,
}

internal data class GameCardActionResolution(
    val bestFeedIndex: Int,
    val topFeed: GameFeedOption?,
    val allOffline: Boolean,
    val primaryActionKind: PrimaryActionKind,
    val longActionKind: GameLongActionKind?,
)

internal fun resolveGameCardActions(
    game: GameEventItem,
    unhealthyIds: Set<String>,
    hasReminder: Boolean,
    nowEpochSec: Long,
    replaysLocked: Boolean,
    canMutateReminders: Boolean,
    hasTvMultiViewAction: Boolean,
    preferBroadcastPickerWhenMultiple: Boolean = true,
): GameCardActionResolution {
    val bestIdx = selectHealthyFeedIndex(game.feeds, unhealthyIds)
    val topFeed = game.feeds.getOrNull(bestIdx)
    val allOffline = game.feeds.isNotEmpty() && game.feeds.all { it.channelId in unhealthyIds }
    val rawPrimary = GameScorecardPolicy.resolvePrimaryActionKind(
        game = game,
        topFeed = topFeed,
        allFeedsOffline = allOffline,
        hasReminder = if (canMutateReminders) hasReminder else null,
        nowEpochSec = nowEpochSec,
        preferBroadcastPickerWhenMultiple = preferBroadcastPickerWhenMultiple,
    )
    val primaryKind = if (rawPrimary == PrimaryActionKind.WATCH_REPLAY && replaysLocked) {
        PrimaryActionKind.NONE
    } else {
        rawPrimary
    }
    val hasReplay = !replaysLocked && (game.matchedReplay != null || (game.catchupChannelId != null && game.catchupProgram != null))
    val longKind = when {
        hasTvMultiViewAction || game.feeds.size > 1 -> GameLongActionKind.OPTIONS
        !game.isLive && !game.isCompleted && game.startTs > nowEpochSec && canMutateReminders ->
            if (hasReminder) GameLongActionKind.REMOVE_REMINDER else GameLongActionKind.SET_REMINDER
        game.isCompleted && hasReplay -> GameLongActionKind.WATCH_REPLAY
        else -> null
    }
    return GameCardActionResolution(
        bestFeedIndex = bestIdx,
        topFeed = topFeed,
        allOffline = allOffline,
        primaryActionKind = primaryKind,
        longActionKind = longKind,
    )
}

@Composable
internal fun GameLongActionKind.label(): String = stringResource(
    when (this) {
        GameLongActionKind.OPTIONS -> Res.string.sports_card_options
        GameLongActionKind.SET_REMINDER -> Res.string.sports_action_set_reminder
        GameLongActionKind.REMOVE_REMINDER -> Res.string.sports_action_remove_reminder
        GameLongActionKind.WATCH_REPLAY -> Res.string.sports_action_watch_replay
    },
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GameHubTab(
    providerEvents: List<GameEventItem>,
    state: MainUiState,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone,
    isPhoneCompact: Boolean,
    onOpenBoxScore: (GameEventItem) -> Unit = {},
    onRecordFocusForBoxScore: (FocusRequester) -> Unit = {},
    eventsReady: Boolean = true,
) {
    var broadcastPickerGame by remember { mutableStateOf<GameEventItem?>(null) }
    val requestNotifyPermission = rememberPlatformNotificationPermissionRequester()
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
        val base = if (state.selectedLeague != "all") {
            state.games.distinctBy { it.gameId }
        } else {
            val namedFeeds = state.games.flatMap { game -> game.feeds.filter { it.carriageConfidence == "live_event" }.map { it.channelId } }.toSet()
            val listings = providerEvents.filter { !it.isCompleted && (it.startTs > 0 || it.feeds.none { f -> f.channelId in namedFeeds }) }
            (listings + state.games)
                .distinctBy { it.gameId }
                .sortedWith(
                    compareBy<GameEventItem> { !it.isLive }
                        .thenBy { it.isCompleted }
                        .thenBy { if (it.startTs == 0L) Long.MAX_VALUE else it.startTs },
                )
        }
        if (replaysLocked) {
            base.map { g -> if (g.isCompleted) g.copy(matchedReplay = null, catchupChannelId = null, catchupProgram = null) else g }
        } else {
            base
        }
    }
    val restoreLeague = eventsReady && state.pendingContentFocusRestore &&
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
            state.lastScoresRefreshEpochSec.takeIf { it > 0.0 }?.let { epoch ->
                // UI-PB-P2-6: Convert epoch seconds to Long before scaling to millis (avoid Double multiplication drift).
                LocaleFormatters.formatDateTimeWithZone(
                    epochMillis = epoch.toLong() * 1_000L,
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
                    color = DialbirdAccentText, fontSize = 13.sp, modifier = Modifier.weight(1f),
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
                ProvideSharedShimmerPhase {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = if (isPhoneCompact) 300.dp else 260.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(6, key = { "shimmer_$it" }, contentType = { "shimmer" }) {
                            DialbirdShimmerBox(Modifier.fillMaxWidth().height(128.dp), cornerRadius = 10.dp)
                        }
                    }
                }
            } else DialbirdInfoCard(
                title = stringResource(
                    when {
                        state.scoresStale -> Res.string.sports_scores_unavailable_title
                        !state.hasLoadedScoresOnce -> Res.string.sports_loading_events_title
                        else -> Res.string.sports_no_events_filter_title
                    },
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
                    modifier = Modifier.fillMaxSize().desktopTvDpadFocusFallback(state.isTvDevice),
                    columns = GridCells.Adaptive(minSize = if (isPhoneCompact) 300.dp else 260.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(bottom = 28.dp),
                ) {
                    itemsIndexed(events, key = { _, g -> g.gameId }, contentType = { _, _ -> "sports_scorecard" }) { _, g ->
                        val cardFocus = remember(g.gameId) { FocusRequester() }
                        val boxScorePillFocus = remember("bs_${g.gameId}") { FocusRequester() }
                        val nowEpochSec = LocalMinuteClockEpoch.current / 1000L
                        val existingReminder = remember(state.reminders, g.gameId) {
                            state.reminders.firstOrNull { it.gameId == g.gameId }
                        }
                        val canMutateReminders = !state.isMutationRestricted
                        val hasTvMultiView = g.hasTvMultiViewAction(state)
                        val resolvedActions = remember(
                            g,
                            state.unhealthyChannelIds,
                            existingReminder,
                            nowEpochSec,
                            replaysLocked,
                            canMutateReminders,
                            hasTvMultiView,
                        ) {
                            resolveGameCardActions(
                                game = g,
                                unhealthyIds = state.unhealthyChannelIds,
                                hasReminder = existingReminder != null,
                                nowEpochSec = nowEpochSec,
                                replaysLocked = replaysLocked,
                                canMutateReminders = canMutateReminders,
                                hasTvMultiViewAction = hasTvMultiView,
                                preferBroadcastPickerWhenMultiple = true,
                            )
                        }
                        val longActionLabel = resolvedActions.longActionKind?.label()
                        val canShowBoxScore = !state.effectiveParentRules.restricted && (g.isLive || g.isCompleted) &&
                            g.league.isNotBlank() &&
                            (g.espnEventId.isNotBlank() || g.gameId.isNotBlank())
                        GameScorecard(
                            modifier = Modifier
                                .focusRequester(cardFocus)
                                .then(restoredSportsFocus(restoreGame == g.gameId, viewModel)),
                            game = g,
                            unhealthyIds = state.unhealthyChannelIds,
                            includeDateForScheduled = true,
                            activeTimeZone = activeTimeZone,
                            use24Hour = state.use24HourTime,
                            primaryActionKindOverride = resolvedActions.primaryActionKind,
                            onAddGame = if (g.canAddLiveGame(state)) ({
                                if (g.feeds.size == 1) viewModel.addGameToMultiView(g, 0)
                                else broadcastPickerGame = g
                            }) else null,
                            boxScoreAction = if (canShowBoxScore) {
                                {
                                    val label = stringResource(Res.string.sports_box_score_button)
                                    DialbirdActionPill(
                                        label = label,
                                        contentDescription = listOf(label, g.title.ifBlank { g.shortTitle })
                                            .filter { it.isNotBlank() }.joinToString(", "),
                                        accentTint = DialbirdAccentText,
                                        focusRequester = boxScorePillFocus,
                                        onClick = {
                                            onRecordFocusForBoxScore(boxScorePillFocus)
                                            onOpenBoxScore(g)
                                        },
                                    )
                                }
                            } else null,
                            longClickLabel = longActionLabel,
                            onFocused = {
                                focusRestore.record(cardFocus)
                                onRecordFocusForBoxScore(cardFocus)
                            },
                            onLongClick = resolvedActions.longActionKind?.let { kind ->
                                {
                                    focusRestore.record(cardFocus)
                                    onRecordFocusForBoxScore(cardFocus)
                                    when (kind) {
                                        GameLongActionKind.OPTIONS -> broadcastPickerGame = g
                                        GameLongActionKind.SET_REMINDER,
                                        GameLongActionKind.REMOVE_REMINDER,
                                        -> {
                                            val topId = resolvedActions.topFeed?.channelId.orEmpty()
                                            toggleSportsGameReminder(viewModel, state, g, topId, existingReminder, requestNotifyPermission)
                                        }
                                        GameLongActionKind.WATCH_REPLAY -> viewModel.openGameReplayIfAvailable(g)
                                    }
                                }
                            },
                            onClick = {
                                focusRestore.record(cardFocus)
                                onRecordFocusForBoxScore(cardFocus)
                                when (resolvedActions.primaryActionKind) {
                                    PrimaryActionKind.WATCH_REPLAY -> viewModel.openGameReplayIfAvailable(g)
                                    PrimaryActionKind.VIEW_BROADCASTS -> broadcastPickerGame = g
                                    PrimaryActionKind.WATCH_LIVE,
                                    PrimaryActionKind.TUNE_PREGAME,
                                    -> viewModel.openGameInSinglePlayer(g, resolvedActions.bestFeedIndex)
                                    PrimaryActionKind.SET_REMINDER,
                                    PrimaryActionKind.REMOVE_REMINDER,
                                    -> {
                                        val topId = resolvedActions.topFeed?.channelId.orEmpty()
                                        toggleSportsGameReminder(viewModel, state, g, topId, existingReminder, requestNotifyPermission)
                                    }
                                    PrimaryActionKind.NONE -> {
                                        if (canShowBoxScore) onOpenBoxScore(g)
                                        else viewModel.showToast(noChannelMatchedToast)
                                    }
                                }
                            },
                        )
                    }
                }
            }
            if (!state.isTvDevice) {
                PullToRefreshBox(
                    isRefreshing = state.sportsRefreshing,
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
            onAddToMultiView = if (g.canAddLiveGame(state)) ({ idx ->
                if (viewModel.playback.addLiveChannelToMultiView(g.feeds[idx].channelId)) broadcastPickerGame = null
            }) else null,
            onOpenBoxScore = if (!state.effectiveParentRules.restricted && (g.isLive || g.isCompleted) && g.league.isNotBlank() && (g.espnEventId.isNotBlank() || g.gameId.isNotBlank())) ({
                broadcastPickerGame = null
                onOpenBoxScore(g)
            }) else null,
            onDismiss = { broadcastPickerGame = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GameScorecard(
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
    longClickLabel: String? = null,
    primaryActionKindOverride: PrimaryActionKind? = null,
    boxScoreAction: (@Composable () -> Unit)? = null,
    onAddGame: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val liveRailColor = DialbirdLiveGreen
    val isTv = LocalIsTvDevice.current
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
    val actionKind = primaryActionKindOverride ?: remember(game, topFeed, allOffline) {
        GameScorecardPolicy.resolvePrimaryActionKind(game, topFeed, allOffline)
    }
    val actionLabel = if (actionKind == PrimaryActionKind.VIEW_BROADCASTS && game.feeds.size > 1) {
        stringResource(Res.string.sports_action_broadcasts_count, game.feeds.size)
    } else {
        primaryActionDisplayLabel(actionKind)
    }
    val resolvedLongClickLabel = if (onLongClick != null) {
        longClickLabel ?: stringResource(Res.string.sports_card_options)
    } else {
        null
    }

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
        longClickLabel = resolvedLongClickLabel,
        onClick = onClick,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(liveRailMod)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // A long network name must not consume the status tag's entire row.
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FlowRow(
                    modifier = Modifier.align(Alignment.CenterVertically),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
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
                        modifier = Modifier.align(Alignment.CenterVertically).padding(start = 6.dp),
                        color = DialbirdAccentText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val showBadges = isTv && maxWidth >= 220.dp * LocalDensity.current.fontScale &&
                    awayName.isNotBlank() && homeName.isNotBlank()
                if (showBadges) {
                    // Keep both teams in the same visual order as the LTR score pair.
                    androidx.compose.runtime.CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            MatchupTeam(awayName, game.awayTeam.abbreviation, Modifier.weight(1f))
                            Text(
                                // UI-PB-P2-6: Preserve LTR numeric score ordering inside RTL locales via bidiWrap.
                                text = if (awayNum != null && homeNum != null) {
                                    LocaleFormatters.bidiWrap("$awayScore – $homeScore", isRtl)
                                } else {
                                    stringResource(Res.string.common_vs)
                                },
                                color = DialbirdWhite,
                                style = TabularTextStyle,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                            )
                            MatchupTeam(homeName, game.homeTeam.abbreviation, Modifier.weight(1f))
                        }
                    }
                } else Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (homeName.isBlank() && awayName.isBlank()) {
                        Text(
                            game.title, color = DialbirdWhite, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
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
            }

            Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))

            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = actionLabel,
                        color = when (actionKind) {
                            PrimaryActionKind.WATCH_LIVE -> DialbirdLiveGreen
                            PrimaryActionKind.TUNE_PREGAME,
                            PrimaryActionKind.WATCH_REPLAY,
                            PrimaryActionKind.VIEW_BROADCASTS,
                            PrimaryActionKind.SET_REMINDER,
                            PrimaryActionKind.REMOVE_REMINDER,
                            -> DialbirdAccentText
                            else -> DialbirdTextSubtle
                        },
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val detail = when {
                        allOffline -> stringResource(Res.string.sports_feed_offline)
                        actionKind == PrimaryActionKind.VIEW_BROADCASTS -> ""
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
                        )
                    }
                }
                if (boxScoreAction != null) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { boxScoreAction() }
                }
            }
            if (onAddGame != null) {
                val label = stringResource(Res.string.multiview_add_feed)
                DialbirdActionPill(
                    label = label,
                    contentDescription = "$label, ${game.title.ifBlank { game.shortTitle }}",
                    accentTint = DialbirdLiveGreen,
                    onClick = onAddGame,
                )
            }
        }
    }
}

@Composable
private fun MatchupTeam(name: String, abbreviation: String, modifier: Modifier = Modifier) {
    val palette = LocalDialbirdColors.current
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        val badgeSize = 44.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        Box(
            Modifier.defaultMinSize(minWidth = badgeSize, minHeight = badgeSize)
                .clip(CircleShape).background(palette.pillIdle).padding(horizontal = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                abbreviation.ifBlank { name.take(3) },
                color = palette.accentText,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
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
