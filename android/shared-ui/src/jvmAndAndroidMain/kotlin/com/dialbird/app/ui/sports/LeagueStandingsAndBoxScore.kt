package com.dialbird.app.ui.sports

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.SportsHubUiState
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.LeagueMeta
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.ClubhouseFocus
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdCardSurfaceFocused
import com.dialbird.app.ui.theme.DialbirdDrawerBlack
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdInfoCard
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdObsidian
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import java.util.Locale

internal fun boxScoreAthletesPerCard(isTv: Boolean, fontScale: Float): Int = when {
    fontScale >= 1.5f -> 1
    isTv -> 2
    else -> 4
}

/**
 * UI-PB-P1-11: TV D-pad focusable container card so read-only standings divisions and box-score
 * sections can be traversed and scrolled cleanly on D-pad-only TV devices with a visible focus ring.
 */
@Composable
internal fun FocusableSportsInfoCard(
    backgroundColor: Color = DialbirdCardSurface,
    padding: Dp = 12.dp,
    verticalSpacing: Dp = 6.dp,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(SportsTeamDialogCardShape)
            .background(if (focused) DialbirdCardSurfaceFocused else backgroundColor)
            .border(
                width = if (focused) 2.5.dp else 1.dp,
                color = if (focused) ClubhouseFocus else DialbirdCardDivider,
                shape = SportsTeamDialogCardShape,
            )
            .onFocusChanged { focused = it.isFocused }
            .focusable()
            .padding(padding),
        verticalArrangement = Arrangement.spacedBy(verticalSpacing),
        content = content,
    )
}

@Composable
internal fun LeagueStandingsTab(
    state: MainUiState,
    standingsLeagues: List<LeagueMeta>,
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
                    CircularProgressIndicator(color = DialbirdAccentText)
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
                val stableGroupKeys = remember(standings.groups) {
                    val seen = HashMap<String, Int>(standings.groups.size)
                    standings.groups.map { group ->
                        val base = group.name.ifBlank { "division" }
                        val count = (seen[base] ?: 0) + 1
                        seen[base] = count
                        if (count == 1) "standings_group_$base" else "standings_group_${base}_$count"
                    }
                }
                val rowsPerCard = if (LocalDensity.current.fontScale >= 1.5f) 2 else 6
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
                    standings.groups.forEachIndexed { groupIdx, group ->
                        val usePoints = group.entries.none { it.winPercent.isNotBlank() } && group.entries.any { it.points.isNotBlank() }
                        itemsIndexed(
                            group.entries.chunked(rowsPerCard).ifEmpty { listOf(emptyList()) },
                            key = { chunk, _ -> "${stableGroupKeys[groupIdx]}_$chunk" },
                            contentType = { _, _ -> "standings_group" },
                        ) { chunk, rows ->
                            FocusableSportsInfoCard(
                                backgroundColor = DialbirdCardSurface,
                                padding = 12.dp,
                                verticalSpacing = 6.dp,
                            ) {
                                if (group.name.isNotBlank()) {
                                    Text(
                                        text = group.name,
                                        color = DialbirdWhite,
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                                BoxWithConstraints(Modifier.fillMaxWidth()) {
                                    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
                                    val stacked = maxWidth < 360.dp * scale
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        StandingsLine(
                                            rank = "#",
                                            team = stringResource(Res.string.sports_standings_col_team),
                                            record = stringResource(Res.string.sports_standings_col_wl),
                                            points = stringResource(if (usePoints) Res.string.sports_standings_col_pts else Res.string.sports_standings_col_pct),
                                            behind = stringResource(Res.string.sports_standings_col_gb),
                                            scale = scale,
                                            stacked = stacked,
                                            header = true,
                                        )
                                        Box(Modifier.fillMaxWidth().height(1.dp).background(DialbirdCardDivider))
                                        rows.forEachIndexed { idx, row ->
                                            val ties = row.ties.takeIf { it.isNotBlank() && it != "0" }
                                            StandingsLine(
                                                rank = (row.seed ?: (chunk * rowsPerCard + idx + 1)).toString(),
                                                team = row.teamName.ifBlank { row.abbreviation },
                                                record = listOfNotNull(row.wins, row.losses, ties).joinToString("-"),
                                                points = if (usePoints) row.points else row.winPercent,
                                                behind = row.gamesBack,
                                                scale = scale,
                                                stacked = stacked,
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

@Composable
private fun StandingsLine(
    rank: String,
    team: String,
    record: String,
    points: String,
    behind: String,
    scale: Float,
    stacked: Boolean,
    header: Boolean = false,
) {
    val statColor = if (header) DialbirdTextSubtle else DialbirdTextMuted
    val size = if (header) 11.sp else 12.sp
    val statStyle = if (header) TabularTextStyle else TabularTextStyle.copy(textDirection = TextDirection.Ltr)
    val stats: @Composable RowScope.() -> Unit = {
        Text(
            record.ifBlank { "—" },
            color = if (header) statColor else DialbirdWhite,
            style = statStyle,
            fontSize = size,
            textAlign = TextAlign.Center,
            modifier = if (stacked) Modifier.weight(1.5f) else Modifier.width(74.dp * scale),
        )
        Text(
            points.ifBlank { "—" },
            color = statColor,
            style = statStyle,
            fontSize = size,
            textAlign = TextAlign.Center,
            modifier = if (stacked) Modifier.weight(1f) else Modifier.width(50.dp * scale),
        )
        Text(
            behind.ifBlank { "—" },
            color = statColor,
            style = statStyle,
            fontSize = size,
            textAlign = TextAlign.Center,
            modifier = if (stacked) Modifier.weight(1f) else Modifier.width(42.dp * scale),
        )
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(rank, color = statColor, style = TabularTextStyle, fontSize = size, modifier = Modifier.width(24.dp * scale))
            Text(
                team,
                color = if (header) statColor else DialbirdWhite,
                fontSize = if (header) size else 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = if (stacked) 2 else 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (!stacked) stats()
        }
        if (stacked) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), content = stats)
        }
    }
}

@Composable
internal fun PeriodScores(scores: List<String>, periodCount: Int) {
    if (periodCount <= 0) return
    // Both teams reserve the same cells, including extra innings or a skipped final period.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val cell = 28.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
            val columns = (maxWidth / cell).toInt().coerceIn(1, periodCount)
            Column {
                for (first in 0 until periodCount step columns) {
                    Row(Modifier.fillMaxWidth()) {
                        repeat(columns) { offset ->
                            val period = first + offset
                            if (period >= periodCount) {
                                Box(Modifier.weight(1f))
                            } else {
                                Text(
                                    text = scores.getOrNull(period)?.takeIf { it.isNotBlank() } ?: "—",
                                    color = DialbirdTextMuted,
                                    style = TabularTextStyle,
                                    fontSize = 12.sp,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.weight(1f),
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
internal fun BoxScoreDialog(
    game: GameEventItem,
    sportsState: SportsHubUiState,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    val eventId = game.espnEventId.ifBlank { game.gameId }
    val boxScore = sportsState.boxScoresByEventId[eventId]
        ?: sportsState.activeBoxScore?.takeIf { it.espnEventId == eventId || it.gameId == game.gameId }
    val isTv = LocalIsTvDevice.current
    val closeFocus = remember { FocusRequester() }
    val refreshFocus = remember { FocusRequester() }
    var wasLoading by remember { mutableStateOf(sportsState.isLoadingBoxScore) }
    var restoreRefreshFocus by remember { mutableStateOf(false) }

    LaunchedEffect(sportsState.isLoadingBoxScore, isTv) {
        if (wasLoading && !sportsState.isLoadingBoxScore && restoreRefreshFocus && isTv) {
            restoreRefreshFocus = false
            withFrameNanos { }
            if (!refreshFocus.requestFocusSafely()) closeFocus.requestFocusSafely()
        }
        wasLoading = sportsState.isLoadingBoxScore
    }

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
                focusRequester = refreshFocus,
                onClick = {
                    restoreRefreshFocus = true
                    onRefresh()
                },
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
                    CircularProgressIndicator(color = DialbirdAccentText)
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
                val athletesPerCard = boxScoreAthletesPerCard(isTv, LocalDensity.current.fontScale)
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val away = boxScore.awayTeam
                    val home = boxScore.homeTeam
                    if (away != null || home != null) {
                        item(key = "box_score_header", contentType = "box_score_header") {
                            FocusableSportsInfoCard(
                                backgroundColor = DialbirdObsidian,
                                padding = 10.dp,
                                verticalSpacing = 6.dp,
                            ) {
                                val periods = maxOf(away?.linescores?.size ?: 0, home?.linescores?.size ?: 0)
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

                                        Text(
                                            text = team.score.ifBlank { "—" },
                                            color = DialbirdLiveGreen,
                                            style = TabularTextStyle,
                                            fontSize = 16.sp,
                                            fontWeight = FontWeight.Bold,
                                        )
                                    }
                                    PeriodScores(team.linescores, periods)
                                }
                            }
                        }
                    }

                    if (boxScore.leadersSummary.isNotEmpty()) {
                        item(key = "box_leaders", contentType = "box_leaders") {
                            FocusableSportsInfoCard(
                                backgroundColor = DialbirdCardSurface,
                                padding = 10.dp,
                                verticalSpacing = 4.dp,
                            ) {
                                boxScore.leadersSummary.forEach { line ->
                                    Text(text = line, color = DialbirdAccentText, fontSize = 12.sp)
                                }
                            }
                        }
                    }

                    listOfNotNull(away, home).forEachIndexed { teamIdx, team ->
                        val teamKey = team.teamId.ifBlank { team.abbreviation.ifBlank { "team_$teamIdx" } }
                        team.teamStats.chunked(6).forEachIndexed { chunk, stats ->
                            item(key = "team_stats_${teamKey}_${teamIdx}_$chunk", contentType = "box_team_stats") {
                                FocusableSportsInfoCard(
                                    backgroundColor = DialbirdCardSurface,
                                    padding = 10.dp,
                                    verticalSpacing = 4.dp,
                                ) {
                                    Text(
                                        text = team.teamName.ifBlank { team.abbreviation },
                                        color = DialbirdWhite,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                    stats.forEach { stat ->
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
                                // UI-PB-P2-6: Show ALL athletes (no silent 12-item truncation); chunk into focusable cards for smooth TV scroll.
                                val athleteChunks = cat.athletes.chunked(athletesPerCard)
                                athleteChunks.forEachIndexed { chunkIdx, chunk ->
                                    item(key = "players_${teamKey}_${teamIdx}_${cat.name}_${catIdx}_$chunkIdx", contentType = "box_players") {
                                        FocusableSportsInfoCard(
                                            backgroundColor = DialbirdCardSurface,
                                            padding = 10.dp,
                                            verticalSpacing = 4.dp,
                                        ) {
                                            Text(
                                                text = "${team.abbreviation.ifBlank { team.teamName }} · ${cat.name}",
                                                color = DialbirdAccentText,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Bold,
                                            )
                                            chunk.forEach { player ->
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
}
