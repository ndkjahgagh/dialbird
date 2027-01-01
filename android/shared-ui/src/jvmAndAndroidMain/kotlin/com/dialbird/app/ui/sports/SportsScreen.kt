package com.dialbird.app.ui.sports

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.SportsSubTab
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.shortLabelRes
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.PrimaryActionKind
import com.dialbird.app.sports.selectHealthyFeedIndex
import com.dialbird.app.ui.ReminderAlarmNotice
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.SnapshotKey
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdCardSurfaceFocused
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.rememberEpgNowBucketSecState
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

internal val SportsSubTabShape = RoundedCornerShape(8.dp)
internal val SportsIndicatorShape = RoundedCornerShape(1.5.dp)
internal val SportsProgressShape = RoundedCornerShape(2.dp)
internal val SportsLeagueBarShape = RoundedCornerShape(10.dp)
internal val SportsSpotlightShape = RoundedCornerShape(12.dp)
internal val SportsTeamDialogCardShape = RoundedCornerShape(10.dp)
private val SPORTS_TABS_ALL = SportsSubTab.entries
private val SPORTS_TABS_NO_REPLAYS = SportsSubTab.entries.filter { it != SportsSubTab.REPLAYS }

@Composable
internal fun primaryActionDisplayLabel(kind: PrimaryActionKind): String =
    stringResource(DialbirdStringMappers.primaryActionLabelRes(kind))

/**
 * UI-PB-P1-10 & P3-3: Single reminder mutation entrypoint enforcing `isMutationRestricted` across all Sports surfaces.
 */
internal fun toggleSportsGameReminder(
    viewModel: DialbirdStore,
    state: MainUiState,
    game: GameEventItem,
    channelId: String,
    existingReminder: ReminderEntity?,
    requestNotifyPermission: () -> Unit = {},
) {
    if (state.isMutationRestricted) return
    if (existingReminder != null) {
        viewModel.cancelReminder(existingReminder.reminderId)
    } else {
        requestNotifyPermission()
        viewModel.scheduleReminder(
            title = game.title.ifBlank { game.shortTitle },
            subtitle = game.broadcastNetworks.firstOrNull().orEmpty(),
            channelId = channelId,
            gameId = game.gameId,
            triggerEpochSec = game.startTs,
        )
    }
}

/**
 * UI-PB-P1-10 & UI-PB-P2-6: Immediately kick out of REPLAYS when `replaysLocked == true`,
 * but wait until initial catalog & scores load finish before resetting `REPLAYS` when empty.
 */
internal fun shouldResetReplaysTab(
    activeSportsTab: SportsSubTab,
    hasReplays: Boolean,
    replaysLocked: Boolean,
    hasLoadedCatalog: Boolean,
    hasLoadedScoresOnce: Boolean,
    isSyncing: Boolean,
): Boolean {
    if (activeSportsTab != SportsSubTab.REPLAYS) return false
    if (replaysLocked) return true
    if (hasReplays) return false
    return hasLoadedCatalog && hasLoadedScoresOnce && !isSyncing
}

internal fun GameEventItem.canAddLiveGame(state: MainUiState): Boolean =
    isLive && !isCompleted && state.enabledModules.effectiveSports && state.enabledModules.iptvLive &&
        !state.isProfileSelectionRequired && !state.effectiveParentRules.restricted &&
        state.multiViewBudget.isMultiViewSupported && !state.cast.isConnectingOrConnected &&
        feeds.any { it.channelId !in state.unhealthyChannelIds && state.channelPrefs[it.channelId]?.hidden != true }

internal fun GameEventItem.hasTvMultiViewAction(state: MainUiState): Boolean =
    state.isTvDevice && canAddLiveGame(state)

internal fun GameEventItem.canOpenBoxScore(allowBoxScore: Boolean): Boolean =
    allowBoxScore && (isLive || isCompleted) && league.isNotBlank() &&
        (espnEventId.isNotBlank() || gameId.isNotBlank())

internal fun GameEventItem.canOpenBoxScore(state: MainUiState): Boolean =
    canOpenBoxScore(allowBoxScore = !state.effectiveParentRules.restricted)

internal fun GameEventItem.liveMultiViewAction(
    state: MainUiState,
    viewModel: DialbirdStore,
    onPickBroadcast: (GameEventItem) -> Unit,
): (() -> Unit)? = if (canAddLiveGame(state)) {
    {
        if (feeds.size == 1) viewModel.addGameToMultiView(this, 0)
        else onPickBroadcast(this)
    }
} else null

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SportsPullToRefreshContainer(
    isTvDevice: Boolean,
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (!isTvDevice) {
        PullToRefreshBox(
            isRefreshing = isRefreshing,
            onRefresh = onRefresh,
            modifier = modifier,
        ) { content() }
    } else {
        Box(modifier) { content() }
    }
}

@Composable
internal fun SportsBroadcastPickerHost(
    game: GameEventItem?,
    state: MainUiState,
    viewModel: DialbirdStore,
    feedOfflineToast: String,
    onOpenGame: (GameEventItem, Int) -> Unit,
    onOpenBoxScore: (GameEventItem) -> Unit,
    onDismiss: () -> Unit,
) {
    val g = game ?: return
    val recIdx = selectHealthyFeedIndex(g.feeds, state.unhealthyChannelIds)
    BroadcastPickerDialog(
        title = g.title.ifBlank { g.shortTitle },
        feeds = g.feeds,
        recommendedIndex = recIdx,
        activeIndex = recIdx,
        isInPlayer = false,
        unhealthyIds = state.unhealthyChannelIds,
        onSelectFeed = { idx ->
            onDismiss()
            onOpenGame(g, idx)
        },
        onOfflineSelected = { viewModel.showToast(feedOfflineToast) },
        onAddToMultiView = if (g.canAddLiveGame(state)) ({ idx ->
            if (viewModel.playback.addLiveChannelToMultiView(g.feeds[idx].channelId)) onDismiss()
        }) else null,
        onOpenBoxScore = if (g.canOpenBoxScore(state)) ({
            onDismiss()
            onOpenBoxScore(g)
        }) else null,
        onDismiss = onDismiss,
    )
}

@Composable
internal fun restoredSportsFocus(restore: Boolean, viewModel: DialbirdStore): Modifier {
    val requester = remember { FocusRequester() }
    LaunchedEffect(restore, requester) {
        if (!restore) return@LaunchedEffect
        withFrameNanos { }
        runCatching { requester.requestFocus() }
        viewModel.catalog.consumePendingContentFocusRestore()
    }
    return if (restore) Modifier.focusRequester(requester) else Modifier
}

@Composable
fun SportsScreen(
    state: MainUiState,
    viewModel: DialbirdStore,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    isPhoneCompact: Boolean = false,
) {
    val nowSecState = rememberEpgNowBucketSecState()
    val replaysLocked = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays
    // An empty result and a pending projection have different tab/focus semantics.
    // P16-01: Key teardown only on rules/profile so catalog or event updates never flicker or drop TV focus.
    val projection by androidx.compose.runtime.key(state.effectiveParentRules, state.activeProfile.id) {
        produceState<Pair<Map<String, ChannelEntity>, List<GameEventItem>>?>(
            initialValue = null,
            SnapshotKey(state.visibleChannels),
            SnapshotKey(state.sources),
            SnapshotKey(state.providerEvents),
        ) {
            value = withContext(Dispatchers.Default) {
                val enabledSourceIds = state.sources.filter { it.enabled }.mapTo(HashSet()) { it.id }
                val channels = state.visibleChannels
                    .filter { it.sourceId in enabledSourceIds && state.effectiveParentRules.allows(it) }
                    .associateBy { it.channelId }
                val events = if (channels.isEmpty()) emptyList() else state.providerEvents.mapNotNull { event ->
                    val feeds = event.feeds.filter { it.channelId in channels }
                    if (feeds.isEmpty()) null else event.copy(feeds = feeds, primaryChannelId = feeds.first().channelId)
                }
                channels to events
            }
        }
    }
    val eventsReady = projection != null
    val availableChannels = projection?.first.orEmpty()
    val providerEvents = projection?.second.orEmpty()
    val catchup by remember(providerEvents, state.myTeams, state.games, availableChannels, replaysLocked, nowSecState) {
        derivedStateOf {
            if (replaysLocked) {
                emptyList()
            } else {
                val now = nowSecState.value
                val seen = LinkedHashMap<Pair<String?, Long?>, GameEventItem>()
                fun consider(event: GameEventItem) {
                    if (!event.isCompleted) return
                    val channel = availableChannels[event.catchupChannelId] ?: return
                    val program = event.catchupProgram ?: return
                    if (!StreamUrlResolver.isCatchupAvailable(channel, program, now)) return
                    seen.putIfAbsent(event.catchupChannelId to program.startEpochSec, event)
                }
                providerEvents.forEach(::consider)
                state.myTeams.forEach { team -> team.recentResults.forEach(::consider) }
                state.games.forEach(::consider)
                seen.values.toList()
            }
        }
    }
    // UI-PB-P1-10: Gate Continue Watching replays and Replays tab strictly on !replaysLocked.
    val hasContinueWatchingReplays = remember(state.continueWatching, state.sportsReplays, replaysLocked) {
        if (replaysLocked) {
            false
        } else {
            // Any provider replay already makes the tab visible below.
            state.continueWatching.any { it.itemType.equals("catchup", ignoreCase = true) }
        }
    }
    val hasReplays = !replaysLocked && (catchup.isNotEmpty() || state.sportsReplays.isNotEmpty() || hasContinueWatchingReplays)
    val shouldFallbackFromReplays = (eventsReady || replaysLocked) && shouldResetReplaysTab(
        activeSportsTab = state.activeSportsTab,
        hasReplays = hasReplays,
        replaysLocked = replaysLocked,
        hasLoadedCatalog = state.hasLoadedCatalog,
        hasLoadedScoresOnce = state.hasLoadedScoresOnce,
        isSyncing = state.isSyncing,
    )
    val activeTab = if (shouldFallbackFromReplays || (replaysLocked && state.activeSportsTab == SportsSubTab.REPLAYS)) {
        SportsSubTab.GAME_HUB
    } else {
        state.activeSportsTab
    }
    LaunchedEffect(shouldFallbackFromReplays, activeTab, state.activeSportsTab) {
        if (shouldFallbackFromReplays && activeTab != state.activeSportsTab) {
            viewModel.selectSportsSubTab(activeTab)
        }
    }
    val allowDetails = !state.effectiveParentRules.restricted
    var standingsSelected by rememberSaveable(allowDetails) { mutableStateOf(false) }
    val showStandings = allowDetails && standingsSelected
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
    var boxScoreGame by remember(allowDetails) { mutableStateOf<GameEventItem?>(null) }
    val boxScoreFocusRestore = rememberTvFocusRestoreScope()
    val firstTabFocus = remember { FocusRequester() }
    // UI-PB-P1-11: Restore TV focus cleanly when BoxScoreDialog dismisses.
    RestoreFocusOnOverlayDismiss(
        overlayOpen = boxScoreGame != null,
        restoreTargetProvider = { boxScoreFocusRestore.lastFocused ?: firstTabFocus },
        enabled = state.isTvDevice,
    )
    val openBoxScore: (GameEventItem) -> Unit = { g ->
        val eventId = g.espnEventId.ifBlank { g.gameId }
        if (g.league.isNotBlank() && eventId.isNotBlank()) {
            boxScoreGame = g
            viewModel.loadGameBoxScore("", g.league, eventId)
        }
    }
    val visibleSubTabs = if (hasReplays || (!replaysLocked && activeTab == SportsSubTab.REPLAYS)) {
        SPORTS_TABS_ALL
    } else {
        SPORTS_TABS_NO_REPLAYS
    }
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(modifier = Modifier.fillMaxWidth()) {
            val tabs = rememberScrollState()
            val edgeColor = DialbirdObsidian
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.weight(1f)
                        .drawWithCache {
                            val fade = minOf(18.dp.toPx(), size.width / 3f)
                            val left = Brush.horizontalGradient(listOf(edgeColor, Color.Transparent), 0f, fade)
                            val right = Brush.horizontalGradient(listOf(Color.Transparent, edgeColor), size.width - fade, size.width)
                            val rtl = layoutDirection == LayoutDirection.Rtl
                            onDrawWithContent {
                                drawContent()
                                if (if (rtl) tabs.canScrollForward else tabs.canScrollBackward) drawRect(left)
                                if (if (rtl) tabs.canScrollBackward else tabs.canScrollForward) drawRect(right)
                            }
                        }
                        .horizontalScroll(tabs)
                        .selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    visibleSubTabs.forEachIndexed { idx, tab ->
                        androidx.compose.runtime.key(tab) {
                            SportsSubTabItem(
                                tab = tab,
                                active = !showStandings && tab == activeTab,
                                modifier = if (idx == 0) Modifier.focusRequester(firstTabFocus) else Modifier,
                                onSelect = {
                                    standingsSelected = false
                                    viewModel.selectSportsSubTab(tab)
                                },
                            )
                        }
                    }
                    if (allowDetails) SportsTopTabItem(
                        label = stringResource(Res.string.sports_standings_tab),
                        active = showStandings,
                        onSelect = { standingsSelected = true },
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

        if (!showStandings && !state.isMutationRestricted && state.reminders.any { !it.fired && it.gameId.isNotBlank() }) {
            ReminderAlarmNotice()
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
                scheduleClock = nowSecState,
                    onOpenBoxScore = openBoxScore,
                    onRecordFocusForBoxScore = boxScoreFocusRestore::record,
                )
                SportsSubTab.GAME_HUB -> GameHubTab(
                    providerEvents = providerEvents,
                    eventsReady = eventsReady,
                    state = state,
                    viewModel = viewModel,
                    activeTimeZone = activeTimeZone,
                    isPhoneCompact = isPhoneCompact,
                    onOpenBoxScore = openBoxScore,
                    onRecordFocusForBoxScore = boxScoreFocusRestore::record,
                )
                SportsSubTab.REPLAYS -> GameReplaysTab(
                    catchup = catchup,
                    eventsReady = eventsReady,
                    state = state,
                    viewModel = viewModel,
                )
            }
        }
    }

    if (allowDetails) boxScoreGame?.let { g ->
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

@Composable
private fun SportsSubTabItem(
    tab: SportsSubTab,
    active: Boolean,
    modifier: Modifier = Modifier,
    onSelect: () -> Unit,
) {
    SportsTopTabItem(
        label = stringResource(tab.shortLabelRes()),
        active = active,
        modifier = modifier,
        onSelect = onSelect,
    )
}

@Composable
private fun SportsTopTabItem(
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onSelect: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val indication = LocalIndication.current
    Box(
        modifier.defaultMinSize(minHeight = 48.dp, minWidth = 48.dp)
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
