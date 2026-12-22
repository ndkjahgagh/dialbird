package com.dialbird.app.ui.sports

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import com.dialbird.app.NavSection
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.ui.LocalIsVoiceSearchAvailable
import com.dialbird.app.ui.LocalLaunchVoiceSearch
import com.dialbird.app.ui.theme.ClubhouseTextField
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import java.util.Locale

@Composable
internal fun GameReplaysTab(
    catchup: List<GameEventItem>,
    state: MainUiState,
    viewModel: DialbirdStore,
    eventsReady: Boolean = true,
) {
    // UI-PB-P1-10: Enforce lockReplays fail-closed inside GameReplaysTab itself.
    val replaysLocked = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays
    if (replaysLocked) {
        DialbirdInfoCard(
            title = stringResource(Res.string.sports_no_replays_title),
            body = stringResource(Res.string.sports_no_replays_body),
            actionLabel = stringResource(Res.string.common_open_settings),
            onAction = { viewModel.selectSection(NavSection.SETTINGS) },
        )
        return
    }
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
        }.distinctBy { it.itemKey }
    }
    val catchupGames = remember(catchup, query) {
        val q = query.trim()
        val filtered = if (q.isEmpty()) catchup else catchup.filter { g ->
            g.title.contains(q, ignoreCase = true) ||
                g.leagueLabel.contains(q, ignoreCase = true) ||
                (g.catchupProgram?.title?.contains(q, ignoreCase = true) == true)
        }
        filtered.distinctBy { g ->
            "${g.gameId}|${g.catchupChannelId.orEmpty()}|${g.catchupProgram?.startEpochSec ?: 0L}"
        }
    }
    val filteredVod = remember(state.sportsReplays, query) {
        val q = query.trim()
        val filtered = if (q.isEmpty()) state.sportsReplays else state.sportsReplays.filter {
            it.title.contains(q, ignoreCase = true) || it.categoryName.contains(q, ignoreCase = true)
        }
        filtered.distinctBy { it.replayId }
    }

    val replayMissing = eventsReady && state.pendingContentFocusRestore &&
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
                                                        .background(DialbirdAccentText),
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
                items(
                    catchupGames,
                    key = { g -> "cu_${g.gameId}_${g.catchupChannelId.orEmpty()}_${g.catchupProgram?.startEpochSec ?: 0L}" },
                    contentType = { "catchup_replay_card" },
                ) { g ->
                    DialbirdDoubleRingCard(
                        modifier = restoredSportsFocus(restoreReplay == "cu_${g.gameId}", viewModel),
                        onClick = {
                            replayTarget = "cu_${g.gameId}"
                            viewModel.openGameReplayIfAvailable(g)
                        },
                    ) {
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
                    DialbirdDoubleRingCard(
                        modifier = restoredSportsFocus(restoreReplay == rep.replayId, viewModel),
                        onClick = {
                            replayTarget = rep.replayId
                            viewModel.openSportsReplay(rep)
                        },
                    ) {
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
                                                    .background(DialbirdAccentText),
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
